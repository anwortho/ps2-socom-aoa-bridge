#ifndef __USBAOA_H__
#define __USBAOA_H__

#include <types.h>
#include <irx.h>

#define AOA_STATUS_CONNECTED   (1 << 0)
#define AOA_STATUS_SWITCHING   (1 << 1)
#define AOA_STATUS_ERROR       (1 << 2)
#define AOA_MAX_XFER_SIZE      1536

u32 aoa_get_status(void);
int aoa_send_bulk(const void *data, u32 len);
int aoa_recv_bulk(void *outData, u32 outCap);

#define usbaoa_IMPORTS_start DECLARE_IMPORT_TABLE(usbaoa, 1, 1)
#define usbaoa_IMPORTS_end   END_IMPORT_TABLE

#define I_aoa_get_status DECLARE_IMPORT(4, aoa_get_status)
#define I_aoa_send_bulk  DECLARE_IMPORT(5, aoa_send_bulk)
#define I_aoa_recv_bulk  DECLARE_IMPORT(6, aoa_recv_bulk)

#endif /* __USBAOA_H__ */
