/*
 * fake_smap.irx v0.4 — Exportable Virtual Ethernet II / AOA USB driver for IOP.
 *
 * Stage 7 upgrades:
 *   - Exports 'fakesmap' IOP library via RegisterLibraryEntries(&_exp_fakesmap)
 *     so NetMan shims, ps2ip, and game patches can link directly inside IOP.
 *   - Adds TX/RX/Drop/Byte telemetry via fake_smap_get_stats().
 *   - Adds fake_smap_send_arp_probe() for live PS2 -> AOA -> MiniSlirp verification.
 *   - Zero dynamic allocation; fixed ring buffer safe for 2 MB IOP RAM.
 */
#include "irx_imports.h"
#include "fake_smap.h"

#define MODNAME "socom_fake_smap"
IRX_ID(MODNAME, 0, 4);

extern struct irx_export_table _exp_fakesmap;

#define BRIDGE_MAGIC     0x4F43
#define CMD_RAW_ETH      0x10
#define MAX_ETH_FRAME    FAKESMAP_MAX_ETH_FRAME
#define HEADER_SIZE      8
#define FRAME_BUF_SIZE   (HEADER_SIZE + MAX_ETH_FRAME)
#define RX_RING_SLOTS    8

/* Virtual PS2 MAC matching MiniSlirpEngine.kt */
static const u8 g_virtualMac[6] = { 0x00, 0x13, 0x15, 0x00, 0x00, 0x01 };
static const u8 g_virtualIp[4]  = { 10, 0, 2, 15 };
static const u8 g_gatewayIp[4]  = { 10, 0, 2, 2 };

static u8  g_txUsbBuf[FRAME_BUF_SIZE] __attribute__((aligned(16)));
static u8  g_rxUsbBuf[FRAME_BUF_SIZE] __attribute__((aligned(16)));

typedef struct {
    u16 len;
    u8  data[MAX_ETH_FRAME];
} eth_slot_t;

static eth_slot_t g_rxRing[RX_RING_SLOTS];
static volatile int g_rxHead = 0;
static volatile int g_rxTail = 0;
static int g_rxRingSema = -1;

/* Telemetry counters */
static volatile u32 g_txPackets = 0;
static volatile u32 g_rxPackets = 0;
static volatile u32 g_rxDropped = 0;
static volatile u32 g_txBytes   = 0;
static volatile u32 g_rxBytes   = 0;

int fake_smap_get_mac(u8 outMac[6])
{
    if (!outMac) return -1;
    memcpy(outMac, g_virtualMac, 6);
    return 0;
}

int fake_smap_get_link_status(void)
{
    return (aoa_get_status() & AOA_STATUS_CONNECTED) ? 1 : 0;
}

int fake_smap_get_stats(u32 outStats[5])
{
    if (!outStats) return -1;
    outStats[0] = g_txPackets;
    outStats[1] = g_rxPackets;
    outStats[2] = g_rxDropped;
    outStats[3] = g_txBytes;
    outStats[4] = g_rxBytes;
    return 0;
}

int fake_smap_wrap_eth_frame(const u8 *ethFrame, u16 len, u8 *outBuf, u16 outCap)
{
    if (!ethFrame || !outBuf || len == 0 || len > MAX_ETH_FRAME)
        return -1;
    if (outCap < (u16)(HEADER_SIZE + len))
        return -2;

    outBuf[0] = (u8)(BRIDGE_MAGIC & 0xFF);
    outBuf[1] = (u8)((BRIDGE_MAGIC >> 8) & 0xFF);
    outBuf[2] = CMD_RAW_ETH;
    outBuf[3] = 0xFF; /* broadcast channel for raw Ethernet */
    outBuf[4] = (u8)(len & 0xFF);
    outBuf[5] = (u8)((len >> 8) & 0xFF);
    outBuf[6] = 0;
    outBuf[7] = 0;
    memcpy(&outBuf[HEADER_SIZE], ethFrame, len);
    return (int)(HEADER_SIZE + len);
}

int fake_smap_unwrap_eth_frame(const u8 *usbFrame, u16 usbLen, const u8 **outEth, u16 *outLen)
{
    u16 magic, len;
    if (!usbFrame || !outEth || !outLen || usbLen < HEADER_SIZE)
        return -1;

    magic = (u16)(usbFrame[0] | (usbFrame[1] << 8));
    if (magic != BRIDGE_MAGIC || usbFrame[2] != CMD_RAW_ETH)
        return -2;

    len = (u16)(usbFrame[4] | (usbFrame[5] << 8));
    if (len == 0 || len > MAX_ETH_FRAME || (u16)(HEADER_SIZE + len) > usbLen)
        return -3;

    *outEth = &usbFrame[HEADER_SIZE];
    *outLen = len;
    return 0;
}

int fake_smap_tx_eth(const u8 *ethFrame, u16 len)
{
    int usbLen, sent;
    if (!fake_smap_get_link_status())
        return -1;
    usbLen = fake_smap_wrap_eth_frame(ethFrame, len, g_txUsbBuf, sizeof(g_txUsbBuf));
    if (usbLen <= 0)
        return usbLen;
    sent = aoa_send_bulk(g_txUsbBuf, (u32)usbLen);
    if (sent > 0) {
        g_txPackets++;
        g_txBytes += (u32)len;
    }
    return sent;
}

int fake_smap_rx_eth(u8 *outEth, u16 outCap)
{
    int n = 0;
    if (!outEth || outCap == 0)
        return 0;
    if (g_rxRingSema >= 0) WaitSema(g_rxRingSema);
    if (g_rxHead != g_rxTail) {
        eth_slot_t *slot = &g_rxRing[g_rxTail];
        n = (slot->len <= outCap) ? (int)slot->len : 0;
        if (n > 0)
            memcpy(outEth, slot->data, (u32)n);
        g_rxTail = (g_rxTail + 1) % RX_RING_SLOTS;
    }
    if (g_rxRingSema >= 0) SignalSema(g_rxRingSema);
    return n;
}

int fake_smap_send_arp_probe(void)
{
    /* Ethernet II (14B) + ARP Request (28B) = 42B asking who-has 10.0.2.2 */
    u8 pkt[42];
    memset(pkt, 0, sizeof(pkt));
    /* Dst MAC: broadcast FF:FF:FF:FF:FF:FF */
    memset(&pkt[0], 0xFF, 6);
    /* Src MAC: virtual PS2 MAC */
    memcpy(&pkt[6], g_virtualMac, 6);
    /* EtherType: ARP (0x0806) */
    pkt[12] = 0x08; pkt[13] = 0x06;
    /* HTYPE=1 (Ethernet), PTYPE=0x0800 (IPv4), HLEN=6, PLEN=4, OPER=1 (Request) */
    pkt[14] = 0x00; pkt[15] = 0x01;
    pkt[16] = 0x08; pkt[17] = 0x00;
    pkt[18] = 0x06; pkt[19] = 0x04;
    pkt[20] = 0x00; pkt[21] = 0x01;
    /* Sender MAC & IP (10.0.2.15) */
    memcpy(&pkt[22], g_virtualMac, 6);
    memcpy(&pkt[28], g_virtualIp, 4);
    /* Target MAC (00..) & IP (10.0.2.2) */
    memcpy(&pkt[38], g_gatewayIp, 4);
    return fake_smap_tx_eth(pkt, sizeof(pkt));
}

static void rx_poll_thread(void *arg)
{
    int usbLen;
    const u8 *ethPtr;
    u16 ethLen;
    (void)arg;

    for (;;) {
        if (!(aoa_get_status() & AOA_STATUS_CONNECTED)) {
            DelayThread(50000);
            continue;
        }
        usbLen = aoa_recv_bulk(g_rxUsbBuf, sizeof(g_rxUsbBuf));
        if (usbLen > 0) {
            if (fake_smap_unwrap_eth_frame(g_rxUsbBuf, (u16)usbLen, &ethPtr, &ethLen) == 0) {
                if (g_rxRingSema >= 0) WaitSema(g_rxRingSema);
                int next = (g_rxHead + 1) % RX_RING_SLOTS;
                if (next != g_rxTail) {
                    g_rxRing[g_rxHead].len = ethLen;
                    memcpy(g_rxRing[g_rxHead].data, ethPtr, ethLen);
                    g_rxHead = next;
                    g_rxPackets++;
                    g_rxBytes += (u32)ethLen;
                } else {
                    g_rxDropped++;
                }
                if (g_rxRingSema >= 0) SignalSema(g_rxRingSema);
            }
        } else {
            DelayThread(2000);
        }
    }
}

int _start(int argc, char *argv[])
{
    iop_sema_t sema;
    iop_thread_t th;
    int thid;
    (void)argc;
    (void)argv;

    if (RegisterLibraryEntries(&_exp_fakesmap) != 0) {
        printf("[%s] RegisterLibraryEntries failed!\n", MODNAME);
        return MODULE_NO_RESIDENT_END;
    }

    sema.attr = SA_THFIFO;
    sema.option = 0;
    sema.initial = 1;
    sema.max = 1;
    g_rxRingSema = CreateSema(&sema);

    th.attr = TH_C;
    th.option = 0;
    th.thread = rx_poll_thread;
    th.stacksize = 0x1000;
    th.priority = 0x28;
    thid = CreateThread(&th);
    if (thid >= 0)
        StartThread(thid, NULL);

    printf("[%s] v0.4 live (exported 'fakesmap', MAC %02X:%02X:%02X:%02X:%02X:%02X)\n",
           MODNAME,
           g_virtualMac[0], g_virtualMac[1], g_virtualMac[2],
           g_virtualMac[3], g_virtualMac[4], g_virtualMac[5]);
    return MODULE_RESIDENT_END;
}
