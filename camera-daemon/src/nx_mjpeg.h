#ifndef NX_MJPEG_H
#define NX_MJPEG_H

#include <stdbool.h>
#include "mongoose.h"

void nx_mjpeg_init(void);
void nx_mjpeg_destroy(void);
bool nx_mjpeg_is_available(void);
bool nx_mjpeg_has_clients(void);

/* Single JPEG frame: GET /api/v1/liveview/jpeg?q=75 */
void nx_mjpeg_handle_single(struct mg_connection *nc, struct http_message *hm);

/* Non-blocking MJPEG stream: GET /api/v1/liveview/mjpeg?q=75&fps=20 */
void nx_mjpeg_handle_stream(struct mg_connection *nc, struct http_message *hm);

/* Called from mongoose ev_handler on MG_EV_POLL and MG_EV_CLOSE */
void nx_mjpeg_on_poll(struct mg_connection *nc);
void nx_mjpeg_on_close(struct mg_connection *nc);

#endif
