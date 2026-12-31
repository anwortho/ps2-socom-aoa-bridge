/*
 * aoa_ping.elf v0.3 — PS2 EE live diagnostic by anwortho
 *
 * Loads all 4 IOP modules (cdrom0: first for ISO/NetherSX2, then mass:/ and host:):
 *   1. usbd.irx
 *   2. usb_aoa.irx
 *   3. fake_smap.irx
 *   4. netman_aoa.irx
 *
 * Then checks USB AOA status and sends CMD_PING (0x05) + raw Ethernet II ARP probe
 * (10.0.2.15 -> 10.0.2.2) via CMD_RAW_ETH (0x10), printing real TX/RX bytes.
 */
#include <tamtypes.h>
#include <kernel.h>
#include <sifrpc.h>
#include <loadfile.h>
#include <debug.h>
#include <stdio.h>
#include <string.h>

#define USB_AOA_RPC_ID         0x004F4301
#define USB_AOA_RPC_GET_STATUS 0x01
#define USB_AOA_RPC_SEND_BULK  0x02
#define USB_AOA_RPC_RECV_BULK  0x03

#define AOA_STATUS_CONNECTED   (1 << 0)
#define AOA_STATUS_SWITCHING   (1 << 1)
#define AOA_STATUS_ERROR       (1 << 2)

#define AOA_MAX_XFER_SIZE      1536

#define BRIDGE_MAGIC           0x4F43
#define CMD_PING               0x05
#define CMD_PONG               0x83
#define CMD_RAW_ETH            0x10

static const u8 g_mac[6]  = { 0x00, 0x13, 0x15, 0x00, 0x00, 0x01 };
static const u8 g_ip[4]   = { 10, 0, 2, 15 };
static const u8 g_gw[4]   = { 10, 0, 2, 2 };

typedef struct {
    u32 flags;
    u32 length;
    u8  data[AOA_MAX_XFER_SIZE];
} aoa_xfer_t;

static SifRpcClientData_t g_client __attribute__((aligned(64)));
static aoa_xfer_t g_xfer __attribute__((aligned(64)));
static u32 g_total_tx = 0;
static u32 g_total_rx = 0;

static void sleep_ms(int ms)
{
    int i;
    for (i = 0; i < ms; ++i)
        nopdelay();
}

static int bind_aoa_rpc(void)
{
    int tries;
    for (tries = 0; tries < 50; ++tries) {
        if (SifBindRpc(&g_client, USB_AOA_RPC_ID, 0) >= 0 && g_client.server != NULL)
            return 0;
        sleep_ms(50);
    }
    return -1;
}

static u32 aoa_get_status(void)
{
    g_xfer.flags = 0;
    g_xfer.length = 0;
    SifCallRpc(&g_client, USB_AOA_RPC_GET_STATUS, 0,
               &g_xfer, 16, &g_xfer, 16, NULL, NULL);
    return g_xfer.flags;
}

static int aoa_send_frame(u8 cmd, const u8 *payload, u16 len)
{
    if (len > 1514) return 0;
    g_xfer.data[0] = (u8)(BRIDGE_MAGIC & 0xFF);
    g_xfer.data[1] = (u8)((BRIDGE_MAGIC >> 8) & 0xFF);
    g_xfer.data[2] = cmd;
    g_xfer.data[3] = 0xFF;
    g_xfer.data[4] = (u8)(len & 0xFF);
    g_xfer.data[5] = (u8)((len >> 8) & 0xFF);
    g_xfer.data[6] = 0;
    g_xfer.data[7] = 0;
    memcpy(&g_xfer.data[8], payload, len);

    g_xfer.flags = 0;
    g_xfer.length = (u32)(8 + len);
    SifCallRpc(&g_client, USB_AOA_RPC_SEND_BULK, 0,
               &g_xfer, sizeof(g_xfer), &g_xfer, 16, NULL, NULL);
    if (g_xfer.flags)
        g_total_tx += (u32)(8 + len);
    return (int)g_xfer.flags;
}

static int aoa_send_arp_probe(void)
{
    u8 pkt[42];
    memset(pkt, 0, sizeof(pkt));
    memset(&pkt[0], 0xFF, 6);
    memcpy(&pkt[6], g_mac, 6);
    pkt[12] = 0x08; pkt[13] = 0x06;
    pkt[14] = 0x00; pkt[15] = 0x01;
    pkt[16] = 0x08; pkt[17] = 0x00;
    pkt[18] = 0x06; pkt[19] = 0x04;
    pkt[20] = 0x00; pkt[21] = 0x01;
    memcpy(&pkt[22], g_mac, 6);
    memcpy(&pkt[28], g_ip, 4);
    memcpy(&pkt[38], g_gw, 4);
    return aoa_send_frame(CMD_RAW_ETH, pkt, sizeof(pkt));
}

static int aoa_poll_reply(u8 *outCmd, u16 *outEthType)
{
    g_xfer.flags = 0;
    g_xfer.length = 0;
    SifCallRpc(&g_client, USB_AOA_RPC_RECV_BULK, 0,
               &g_xfer, 16, &g_xfer, sizeof(g_xfer), NULL, NULL);
    if (g_xfer.flags && g_xfer.length >= 8) {
        u16 magic = (u16)(g_xfer.data[0] | (g_xfer.data[1] << 8));
        if (magic == BRIDGE_MAGIC) {
            g_total_rx += g_xfer.length;
            if (outCmd) *outCmd = g_xfer.data[2];
            if (outEthType && g_xfer.data[2] == CMD_RAW_ETH && g_xfer.length >= 22)
                *outEthType = (u16)((g_xfer.data[20] << 8) | g_xfer.data[21]);
            return (int)g_xfer.length;
        }
    }
    return 0;
}

static const char *load_irx_any(const char *cd_path, const char *mass_path, const char *host_path)
{
    if (SifLoadModule(cd_path, 0, NULL) >= 0) return "OK (cdrom0)";
    if (SifLoadModule(mass_path, 0, NULL) >= 0) return "OK (mass)";
    if (SifLoadModule(host_path, 0, NULL) >= 0) return "OK (host)";
    return "FAIL";
}

int main(void)
{
    u32 status, last_status = 0xFFFFFFFF;
    int i, n, got_pong, got_arp;
    u8 cmd;
    u16 etype;

    SifInitRpc(0);
    init_scr();
    scr_clear();
    scr_printf("=== PS2 AOA Net Diagnostic v0.3 by anwortho ===\n");
    scr_printf("[1] usbd.irx       : %s\n",
               load_irx_any("cdrom0:\\USBD.IRX;1", "mass:/usbd.irx", "host:usbd.irx"));
    scr_printf("[2] usb_aoa.irx    : %s\n",
               load_irx_any("cdrom0:\\USB_AOA.IRX;1", "mass:/usb_aoa.irx", "host:usb_aoa.irx"));
    scr_printf("[3] fake_smap.irx  : %s\n",
               load_irx_any("cdrom0:\\FAKE_SMAP.IRX;1", "mass:/fake_smap.irx", "host:fake_smap.irx"));
    scr_printf("[4] netman_aoa.irx : %s\n",
               load_irx_any("cdrom0:\\NETMAN_AOA.IRX;1", "mass:/netman_aoa.irx", "host:netman_aoa.irx"));

    if (bind_aoa_rpc() < 0) {
        scr_printf("[ERR] Cannot bind usb_aoa.irx RPC 0x%08X\n", USB_AOA_RPC_ID);
        while (1) sleep_ms(100);
    }

    scr_printf("[OK] Ready! (On NetherSX2, Status 0x00 is expected.)\n\n");
    for (;;) {
        status = aoa_get_status();
        if (status != last_status) {
            last_status = status;
            scr_printf("Status: 0x%02X %s%s%s\n",
                       (unsigned int)status,
                       (status & AOA_STATUS_CONNECTED) ? "[CONNECTED] " : "",
                       (status & AOA_STATUS_SWITCHING) ? "[SWITCHING] " : "",
                       (status & AOA_STATUS_ERROR)     ? "[ERROR]"      : "");
        }

        if (status & AOA_STATUS_CONNECTED) {
            got_pong = 0;
            got_arp  = 0;
            aoa_send_frame(CMD_PING, (const u8 *)"AOA-V2", 6);
            aoa_send_arp_probe();

            for (i = 0; i < 60; ++i) {
                cmd = 0; etype = 0;
                n = aoa_poll_reply(&cmd, &etype);
                if (n > 0) {
                    if (cmd == CMD_PONG) got_pong = n;
                    if (cmd == CMD_RAW_ETH && etype == 0x0806) got_arp = n;
                }
                if (got_pong && got_arp) break;
                sleep_ms(10);
            }
            scr_printf("PING:%s  ARP:%s  TX:%uB  RX:%uB\n",
                       got_pong ? "PASS" : "WAIT",
                       got_arp  ? "PASS" : "WAIT",
                       (unsigned int)g_total_tx,
                       (unsigned int)g_total_rx);
            for (i = 0; i < 200; ++i) sleep_ms(10);
        } else {
            for (i = 0; i < 50; ++i) sleep_ms(10);
        }
    }
    return 0;
}
