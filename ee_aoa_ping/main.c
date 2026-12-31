/*
 * aoa_ping.elf — Minimal PS2 EE diagnostic tool for usb_aoa.irx (SIF RPC 0x004F4301)
 * Verifies:
 *   1. Loading usbd.irx + usb_aoa.irx
 *   2. Phone USB AOA handshake (AOA_STATUS_CONNECTED)
 *   3. Round-trip BridgeProtocol v2.0 PING -> PONG (MAGIC = 0x4F43)
 *
 * No external libraries required (standard ps2sdk only).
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

typedef struct {
    u32 flags;
    u32 length;
    u8  data[AOA_MAX_XFER_SIZE];
} aoa_xfer_t;

static SifRpcClientData_t g_client __attribute__((aligned(64)));
static aoa_xfer_t g_xfer __attribute__((aligned(64)));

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

static int aoa_send_ping(const char *msg)
{
    u16 len = (u16)strlen(msg);
    if (len > 64) len = 64;

    /* 8-byte little-endian BridgeProtocol header */
    g_xfer.data[0] = (u8)(BRIDGE_MAGIC & 0xFF);
    g_xfer.data[1] = (u8)((BRIDGE_MAGIC >> 8) & 0xFF);
    g_xfer.data[2] = CMD_PING;
    g_xfer.data[3] = 0xFF; /* socketId = broadcast */
    g_xfer.data[4] = (u8)(len & 0xFF);
    g_xfer.data[5] = (u8)((len >> 8) & 0xFF);
    g_xfer.data[6] = 0;
    g_xfer.data[7] = 0;
    memcpy(&g_xfer.data[8], msg, len);

    g_xfer.flags = 0;
    g_xfer.length = (u32)(8 + len);
    SifCallRpc(&g_client, USB_AOA_RPC_SEND_BULK, 0,
               &g_xfer, sizeof(g_xfer), &g_xfer, 16, NULL, NULL);
    return (int)g_xfer.flags;
}

static int aoa_poll_pong(void)
{
    g_xfer.flags = 0;
    g_xfer.length = 0;
    SifCallRpc(&g_client, USB_AOA_RPC_RECV_BULK, 0,
               &g_xfer, 16, &g_xfer, sizeof(g_xfer), NULL, NULL);
    if (g_xfer.flags && g_xfer.length >= 8) {
        u16 magic = (u16)(g_xfer.data[0] | (g_xfer.data[1] << 8));
        u8 cmd = g_xfer.data[2];
        if (magic == BRIDGE_MAGIC && cmd == CMD_PONG)
            return (int)g_xfer.length;
    }
    return 0;
}

static int load_irx_local(const char *path)
{
    int ret = 0;
    int id = SifLoadModule(path, 0, NULL);
    if (id < 0)
        return id;
    (void)ret;
    return id;
}

int main(void)
{
    u32 status, last_status = 0xFFFFFFFF;
    int i, pong_len;

    SifInitRpc(0);
    init_scr();
    scr_clear();
    scr_printf("=== PS2 SOCOM AOA USB Bridge Diagnostic ===\n");
    scr_printf("Loading usbd.irx & usb_aoa.irx from mass:...\n");

    if (load_irx_local("mass:/usbd.irx") < 0)
        load_irx_local("host:usbd.irx");
    if (load_irx_local("mass:/usb_aoa.irx") < 0)
        load_irx_local("host:usb_aoa.irx");

    scr_printf("Binding SIF RPC 0x%08X...\n", USB_AOA_RPC_ID);
    if (bind_aoa_rpc() < 0) {
        scr_printf("[ERR] Could not bind usb_aoa.irx RPC!\n");
        scr_printf("Put usbd.irx & usb_aoa.irx in root of USB drive.\n");
        while (1) sleep_ms(100);
    }

    scr_printf("[OK] Bound! Plug Android phone into PS2 USB port.\n");
    for (;;) {
        status = aoa_get_status();
        if (status != last_status) {
            last_status = status;
            scr_printf("AOA status = 0x%02X %s%s%s\n",
                       (unsigned int)status,
                       (status & AOA_STATUS_CONNECTED) ? "[CONNECTED] " : "",
                       (status & AOA_STATUS_SWITCHING) ? "[SWITCHING] " : "",
                       (status & AOA_STATUS_ERROR)     ? "[ERROR]"      : "");
        }

        if (status & AOA_STATUS_CONNECTED) {
            scr_printf("Sending CMD_PING (0x05) over AOA USB...\n");
            if (aoa_send_ping("SOCOM-AOA-TEST")) {
                pong_len = 0;
                for (i = 0; i < 40; ++i) {
                    pong_len = aoa_poll_pong();
                    if (pong_len > 0) break;
                    sleep_ms(10);
                }
                if (pong_len > 0)
                    scr_printf("[PASS] Received CMD_PONG (%d bytes)! Bridge works.\n", pong_len);
                else
                    scr_printf("[WAIT] No PONG yet. Is Android bridge app open?\n");
            }
            for (i = 0; i < 200; ++i) sleep_ms(10);
        } else {
            for (i = 0; i < 50; ++i) sleep_ms(10);
        }
    }

    return 0;
}
