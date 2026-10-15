/**
 * @file ProxyClient.h
 *
 * @section DESCRIPTION
 *
 * Thin dispatcher over the concrete proxy client implementations (SOCKS5 and HTTP
 * CONNECT), so that tun2socks can pick one at runtime.
 *
 * The object is embedded by value, like the clients it wraps, and its lifecycle is
 * identical to theirs: initialize in down state, wait for the up event, do stream I/O,
 * free from within the handler on error.
 */

#ifndef BADVPN_PROXYCLIENT_PROXYCLIENT_H
#define BADVPN_PROXYCLIENT_PROXYCLIENT_H

#include <stddef.h>
#include <stdint.h>

#include <misc/debug.h>
#include <system/BAddr.h>
#include <system/BReactor.h>
#include <flow/StreamPassInterface.h>
#include <flow/StreamRecvInterface.h>
#include <socksclient/BSocksClient.h>
#include <httpclient/BHttpProxyClient.h>

typedef enum {
    PROXY_TYPE_SOCKS5,
    PROXY_TYPE_HTTP
} ProxyType;

// Same numeric values as BSOCKSCLIENT_EVENT_* and BHTTPPROXYCLIENT_EVENT_*, so events
// from either implementation pass through unchanged.
#define PROXYCLIENT_EVENT_ERROR 1
#define PROXYCLIENT_EVENT_UP 2
#define PROXYCLIENT_EVENT_ERROR_CLOSED 3

typedef void (*ProxyClient_handler) (void *user, int event);

typedef struct {
    ProxyType type;
    union {
        BSocksClient socks;
        BHttpProxyClient http;
    };
} ProxyClient;

/**
 * Initializes a proxy client of the given type.
 *
 * SOCKS5 uses auth_info/num_auth_info; HTTP uses username/password. Each implementation
 * ignores the arguments it does not need.
 *
 * Note that, as in {@link BSocksClient_Init}, auth_info is stored by pointer and must
 * outlive the object.
 *
 * @param o the object
 * @param type which proxy protocol to speak
 * @param server_addr address of the proxy server
 * @param auth_info SOCKS5 authentication methods
 * @param num_auth_info number of entries in auth_info
 * @param username username for HTTP Basic proxy authentication, or NULL
 * @param password password for HTTP Basic proxy authentication, or NULL
 * @param dest_addr address to connect to through the proxy
 * @param handler handler for up and error events
 * @param user value passed to handler
 * @param reactor reactor we live in
 * @return 1 on success, 0 on failure
 */
int ProxyClient_Init (ProxyClient *o, ProxyType type,
                      BAddr server_addr,
                      const struct BSocksClient_auth_info *auth_info, size_t num_auth_info,
                      const char *username, const char *password,
                      BAddr dest_addr,
                      ProxyClient_handler handler, void *user, BReactor *reactor) WARN_UNUSED;

/**
 * Frees the object.
 *
 * @param o the object
 */
void ProxyClient_Free (ProxyClient *o);

/**
 * Returns the send interface. The object must be in up state.
 *
 * @param o the object
 * @return send interface
 */
StreamPassInterface * ProxyClient_GetSendInterface (ProxyClient *o);

/**
 * Returns the receive interface. The object must be in up state.
 *
 * @param o the object
 * @return receive interface
 */
StreamRecvInterface * ProxyClient_GetRecvInterface (ProxyClient *o);

#endif
