/* MIT. Ownership of writable WFD fields on a shared OEM P2P interface. */
#ifndef THINKOS_SHARED_WFD_H
#define THINKOS_SHARED_WFD_H
#include <stddef.h>
int shared_wfd_open(const char *directory, const char *endpoint);
int shared_wfd_pending(void);
int shared_wfd_same_endpoint(void);
int shared_wfd_apply(const char *hex, const char *name);
int shared_wfd_restore(void);
void shared_wfd_close(void);

/* Fixed local supplicant transport; these do not accept socket requests. */
int wpa_cmd(const char *command, char *reply, size_t size);
int wpa_ok(const char *command);
int valid_name(const char *name);
int valid_wfd_element(const char *element);
#endif
