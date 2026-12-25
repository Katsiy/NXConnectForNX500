#ifndef NX_EXT_H
#define NX_EXT_H

#include <stdbool.h>
#include "mongoose.h"

/* GET /api/v1/caps */
void nx_ext_handle_caps(struct mg_connection *nc, struct http_message *hm);

/* /api/v1/lut/... whitelisted Metol LUT management */
void nx_ext_handle_lut(struct mg_connection *nc, struct http_message *hm, struct mg_str *func);

/* POST /api/v1/time/sync?wall=YYYY-MM-DD+HH:MM:SS */
void nx_ext_handle_time(struct mg_connection *nc, struct http_message *hm, struct mg_str *func);

/* /api/v1/sound/... custom shutter sound & audible e-shutter control */
void nx_ext_handle_sound(struct mg_connection *nc, struct http_message *hm, struct mg_str *func);

/* Shared zlib helper for compressed OSD */
bool nx_zlib_available(void);
bool nx_zlib_compress(const unsigned char *src, unsigned long src_len,
                      unsigned char **dst_out, unsigned long *dst_len_out);

#endif
