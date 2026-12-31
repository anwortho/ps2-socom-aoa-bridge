/*
 * fake_smap.h — Public IOP export interface for 'fakesmap' virtual Ethernet driver.
 */
#ifndef __FAKE_SMAP_H__
#define __FAKE_SMAP_H__

#include <tamtypes.h>

#define FAKESMAP_MAX_ETH_FRAME 1514

/* Copy 6-byte virtual PS2 MAC address (00:13:15:00:00:01) */
int fake_smap_get_mac(u8 outMac[6]);

/* Returns 1 when USB AOA bridge is connected (link UP), 0 otherwise */
int fake_smap_get_link_status(void);

/* Transmit raw Ethernet II frame over USB AOA (CMD_RAW_ETH 0x10) */
int fake_smap_tx_eth(const u8 *ethFrame, u16 len);

/* Pop next received Ethernet II frame from RX ring (returns byte length or 0) */
int fake_smap_rx_eth(u8 *outEth, u16 outCap);

/* Copy stats: [0]=txPkts, [1]=rxPkts, [2]=rxDropped, [3]=txBytes, [4]=rxBytes */
int fake_smap_get_stats(u32 outStats[5]);

/* Send an ARP request asking for gateway 10.0.2.2 (live link self-test) */
int fake_smap_send_arp_probe(void);

#define fakesmap_IMPORTS_start DECLARE_IMPORT_TABLE(fakesmap, 1, 1)
#define fakesmap_IMPORTS_end   END_IMPORT_TABLE

#define I_fake_smap_get_mac         DECLARE_IMPORT(4, fake_smap_get_mac)
#define I_fake_smap_get_link_status DECLARE_IMPORT(5, fake_smap_get_link_status)
#define I_fake_smap_tx_eth          DECLARE_IMPORT(6, fake_smap_tx_eth)
#define I_fake_smap_rx_eth          DECLARE_IMPORT(7, fake_smap_rx_eth)
#define I_fake_smap_get_stats       DECLARE_IMPORT(8, fake_smap_get_stats)
#define I_fake_smap_send_arp_probe  DECLARE_IMPORT(9, fake_smap_send_arp_probe)

#endif /* __FAKE_SMAP_H__ */
