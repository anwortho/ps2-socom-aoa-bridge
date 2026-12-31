/*
 * fake_smap.irx v0.3 — Virtual Ethernet II / AOA USB bridge layer inside IOP.
 *
 * Directly imports 'usbaoa' from usb_aoa.irx (no EE involvement required):
 *   - Wraps outgoing Ethernet II frames into BridgeProtocol v2.0 CMD_RAW_ETH (0x10)
 *   - Runs a background RX thread polling aoa_recv_bulk() into a ring buffer
 *   - Exposes fake_smap_tx_eth / fake_smap_rx_eth / fake_smap_get_link_status / fake_smap_get_mac
 */
#include "irx_imports.h"

#define MODNAME "socom_fake_smap"
IRX_ID(MODNAME, 0, 3);

#define BRIDGE_MAGIC     0x4F43
#define CMD_RAW_ETH      0x10
#define MAX_ETH_FRAME    1514
#define HEADER_SIZE      8
#define FRAME_BUF_SIZE   (HEADER_SIZE + MAX_ETH_FRAME)
#define RX_RING_SLOTS    8

/* Virtual PS2 MAC matching MiniSlirpEngine.kt */
static const u8 g_virtualMac[6] = { 0x00, 0x13, 0x15, 0x00, 0x00, 0x01 };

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
    int usbLen;
    if (!fake_smap_get_link_status())
        return -1;
    usbLen = fake_smap_wrap_eth_frame(ethFrame, len, g_txUsbBuf, sizeof(g_txUsbBuf));
    if (usbLen <= 0)
        return usbLen;
    return aoa_send_bulk(g_txUsbBuf, (u32)usbLen);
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

    printf("[%s] v0.3 live (MAC %02X:%02X:%02X:%02X:%02X:%02X, linked to 'usbaoa')\n",
           MODNAME,
           g_virtualMac[0], g_virtualMac[1], g_virtualMac[2],
           g_virtualMac[3], g_virtualMac[4], g_virtualMac[5]);
    return MODULE_RESIDENT_END;
}
