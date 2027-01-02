/*
 * aoa_ping.elf v0.4 — Full-Stack PS2 AOA Diagnostic by anwortho
 *
 * Tests the REAL end-to-end game path with ZERO race condition:
 *   EE (aoa_ping) -> netman_aoa.irx (RPC 0x004F4302) -> fake_smap.irx (fakesmap)
 *                 -> usb_aoa.irx v1.3 (8-slot RX ring) -> usbd.irx -> Android AOA
 */
#include <tamtypes.h>
#include <kernel.h>
#include <sifrpc.h>
#include <loadfile.h>
#include <debug.h>
#include <stdio.h>
#include <string.h>

#define NETMAN_AOA_RPC_ID      0x004F4302
#define RPC_FN_GET_LINK        0x01
#define RPC_FN_GET_MAC         0x02
#define RPC_FN_TX_ETH          0x03
#define RPC_FN_RX_ETH          0x04
#define RPC_FN_GET_STATS       0x05
#define RPC_FN_SEND_ARP_PROBE  0x06

#define MAX_ETH_FRAME          1514

typedef struct {
    u32 result;
    u32 length;
    u32 stats[5];
    u8  mac[8];
    u8  frame[MAX_ETH_FRAME];
} __attribute__((aligned(16))) netman_aoa_rpc_t;

static SifRpcClientData_t g_netman __attribute__((aligned(64)));
static netman_aoa_rpc_t   g_pkt    __attribute__((aligned(64)));

static void sleep_ms(int ms)
{
    int i;
    for (i = 0; i < ms; ++i)
        nopdelay();
}

static int bind_netman(void)
{
    int tries;
    for (tries = 0; tries < 50; ++tries) {
        if (SifBindRpc(&g_netman, NETMAN_AOA_RPC_ID, 0) >= 0 && g_netman.server != NULL)
            return 0;
        sleep_ms(50);
    }
    return -1;
}

static int netman_call(int fn)
{
    g_pkt.result = 0;
    SifCallRpc(&g_netman, fn, 0,
               &g_pkt, sizeof(g_pkt), &g_pkt, sizeof(g_pkt), NULL, NULL);
    return (int)g_pkt.result;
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
    int last_link = -1, link, i, got_arp;
    u32 arp_ok = 0, arp_wait = 0;

    SifInitRpc(0);
    init_scr();
    scr_clear();
    scr_printf("=== PS2 AOA Full-Stack Diagnostic v0.4 by anwortho ===\n");
    scr_printf("[1] usbd.irx       : %s\n",
               load_irx_any("cdrom0:\\USBD.IRX;1", "mass:/usbd.irx", "host:usbd.irx"));
    scr_printf("[2] usb_aoa.irx    : %s\n",
               load_irx_any("cdrom0:\\USB_AOA.IRX;1", "mass:/usb_aoa.irx", "host:usb_aoa.irx"));
    scr_printf("[3] fake_smap.irx  : %s\n",
               load_irx_any("cdrom0:\\FAKE_SMAP.IRX;1", "mass:/fake_smap.irx", "host:fake_smap.irx"));
    scr_printf("[4] netman_aoa.irx : %s\n",
               load_irx_any("cdrom0:\\NETMAN_AOA.IRX;1", "mass:/netman_aoa.irx", "host:netman_aoa.irx"));

    if (bind_netman() < 0) {
        scr_printf("[ERR] Cannot bind netman_aoa.irx RPC 0x%08X\n", NETMAN_AOA_RPC_ID);
        while (1) sleep_ms(100);
    }

    if (netman_call(RPC_FN_GET_MAC)) {
        scr_printf("[OK] Virtual MAC: %02X:%02X:%02X:%02X:%02X:%02X\n\n",
                   g_pkt.mac[0], g_pkt.mac[1], g_pkt.mac[2],
                   g_pkt.mac[3], g_pkt.mac[4], g_pkt.mac[5]);
    }

    for (;;) {
        link = netman_call(RPC_FN_GET_LINK);
        if (link != last_link) {
            last_link = link;
            scr_printf("LINK: %s\n", link ? "UP [CONNECTED]" : "DOWN [WAITING]");
        }

        if (link) {
            got_arp = 0;
            netman_call(RPC_FN_SEND_ARP_PROBE);

            for (i = 0; i < 80; ++i) {
                if (netman_call(RPC_FN_RX_ETH) && g_pkt.length >= 14) {
                    u16 etype = (u16)((g_pkt.frame[12] << 8) | g_pkt.frame[13]);
                    if (etype == 0x0806) {
                        got_arp = 1;
                        break;
                    }
                }
                sleep_ms(10);
            }

            if (got_arp) arp_ok++; else arp_wait++;
            netman_call(RPC_FN_GET_STATS);
            scr_printf("ARP:%s (%u/%u) TX:%u/%uB RX:%u/%uB DROP:%u\n",
                       got_arp ? "PASS" : "WAIT",
                       (unsigned int)arp_ok,
                       (unsigned int)(arp_ok + arp_wait),
                       (unsigned int)g_pkt.stats[0],
                       (unsigned int)g_pkt.stats[3],
                       (unsigned int)g_pkt.stats[1],
                       (unsigned int)g_pkt.stats[4],
                       (unsigned int)g_pkt.stats[2]);
            for (i = 0; i < 150; ++i) sleep_ms(10);
        } else {
            for (i = 0; i < 50; ++i) sleep_ms(10);
        }
    }
    return 0;
}
