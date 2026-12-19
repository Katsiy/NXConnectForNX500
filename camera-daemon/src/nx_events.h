#ifndef NX_EVENTS_H
#define NX_EVENTS_H

#include <stdbool.h>
#include "mongoose.h"

void nx_events_init(void);
void nx_events_destroy(void);
bool nx_events_is_available(void);
bool nx_events_has_clients(void);

/* Non-blocking drain of pending inotify events; call once per poll cycle */
void nx_events_poll_inotify(void);

/* GET /api/v1/fs/events[?since=<id>] (also honors Last-Event-ID header) */
void nx_events_handle_sse(struct mg_connection *nc, struct http_message *hm);

/* Called from mongoose ev_handler on MG_EV_POLL and MG_EV_CLOSE */
void nx_events_on_poll(struct mg_connection *nc);
void nx_events_on_close(struct mg_connection *nc);

#endif
