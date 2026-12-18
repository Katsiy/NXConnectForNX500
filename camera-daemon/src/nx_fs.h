#ifndef NX_FS_H
#define NX_FS_H

#include "mongoose.h"

/* GET /api/v1/fs/dirlist?p=<relative_dcim_dir> */
void nx_fs_handle_dirlist(struct mg_connection *nc, struct http_message *hm);

/* GET /api/v1/fs/thumb?f=<relative_dcim_file>&size=small|large */
void nx_fs_handle_thumb(struct mg_connection *nc, struct http_message *hm);

#endif
