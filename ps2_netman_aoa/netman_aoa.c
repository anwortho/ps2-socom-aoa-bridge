/*
 * netman_aoa.irx v1.0 — Virtual Ethernet / SMAP-ready IOP shim by anwortho.
 *
 * Imports 'fakesmap' (from fake_smap.irx v0.4) and exposes:
 *   1. IOP export library 'netmanaoa' (for NetMan / ps2ip / game patches)
 *   2. SIF RPC server 0x004F4302 so EE games & launchers can directly query
 *      virtual Ethernet link state, MAC, TX/RX stats, send ARP probe, and
 *      exchange raw Ethernet II frames over USB AOA.
 */
#include "irx_imports.h"

#define MODNAME "netman_aoa_anwortho"
IRX_ID(MODNAME, 1, 0);

extern struct irx_export_table _exp_netmanaoa;

#define NETMAN_AOA_RPC_ID      0x004F4302
#define RPC_FN_GET_LINK        0x01
#define RPC_FN_GET_MAC         0x02
#define RPC_FN_TX_ETH          0x03
#define RPC_FN_RX_ETH          0x04
#define RPC_FN_GET_STATS       0x05
#define RPC_FN_SEND_ARP_PROBE  0x06

typedef struct {
    u32 result;
    u32 length;
    u32 stats[5];
    u8  mac[8];
    u8  frame[FAKESMAP_MAX_ETH_FRAME];
} __attribute__((aligned(16))) netman_aoa_rpc_t;

static SifRpcDataQueue_t  g_rpcQueue __attribute__((aligned(16)));
static SifRpcServerData_t g_rpcData  __attribute__((aligned(16)));
static netman_aoa_rpc_t   g_rpcBuf   __attribute__((aligned(16)));

int netman_aoa_get_link(void)
{
    return fake_smap_get_link_status();
}

int netman_aoa_get_mac(u8 outMac[6])
{
    return fake_smap_get_mac(outMac);
}

int netman_aoa_send_eth(const u8 *frame, u16 len)
{
    return fake_smap_tx_eth(frame, len);
}

int netman_aoa_recv_eth(u8 *outFrame, u16 cap)
{
    return fake_smap_rx_eth(outFrame, cap);
}

int netman_aoa_get_stats(u32 outStats[5])
{
    return fake_smap_get_stats(outStats);
}

static void *rpc_handler(int fno, void *buf, int size)
{
    netman_aoa_rpc_t *pkt = (netman_aoa_rpc_t *)buf;
    (void)size;

    if (!pkt) return buf;
    pkt->result = 0;

    switch (fno) {
    case RPC_FN_GET_LINK:
        pkt->result = (u32)fake_smap_get_link_status();
        break;
    case RPC_FN_GET_MAC:
        memset(pkt->mac, 0, sizeof(pkt->mac));
        pkt->result = (fake_smap_get_mac(pkt->mac) == 0) ? 1U : 0U;
        break;
    case RPC_FN_TX_ETH:
        if (pkt->length > 0 && pkt->length <= FAKESMAP_MAX_ETH_FRAME)
            pkt->result = (fake_smap_tx_eth(pkt->frame, (u16)pkt->length) > 0) ? 1U : 0U;
        break;
    case RPC_FN_RX_ETH: {
        int n = fake_smap_rx_eth(pkt->frame, FAKESMAP_MAX_ETH_FRAME);
        pkt->length = (n > 0) ? (u32)n : 0U;
        pkt->result = (n > 0) ? 1U : 0U;
        break;
    }
    case RPC_FN_GET_STATS:
        pkt->result = (fake_smap_get_stats(pkt->stats) == 0) ? 1U : 0U;
        break;
    case RPC_FN_SEND_ARP_PROBE:
        pkt->result = (fake_smap_send_arp_probe() > 0) ? 1U : 0U;
        break;
    default:
        break;
    }
    return buf;
}

static void rpc_thread(void *arg)
{
    (void)arg;
    sceSifSetRpcQueue(&g_rpcQueue, GetThreadId());
    sceSifRegisterRpc(&g_rpcData, NETMAN_AOA_RPC_ID, rpc_handler, &g_rpcBuf, NULL, NULL, &g_rpcQueue);
    sceSifRpcLoop(&g_rpcQueue);
}

int _start(int argc, char *argv[])
{
    iop_thread_t th;
    int thid;
    (void)argc;
    (void)argv;

    if (RegisterLibraryEntries(&_exp_netmanaoa) != 0) {
        printf("[%s] RegisterLibraryEntries failed!\n", MODNAME);
        return MODULE_NO_RESIDENT_END;
    }

    th.attr = TH_C;
    th.option = 0;
    th.thread = rpc_thread;
    th.stacksize = 0x1000;
    th.priority = 0x2A;
    thid = CreateThread(&th);
    if (thid >= 0)
        StartThread(thid, NULL);

    printf("[%s] v1.0 by anwortho live (RPC 0x%08X -> fakesmap)\n",
           MODNAME, NETMAN_AOA_RPC_ID);
    return MODULE_RESIDENT_END;
}
