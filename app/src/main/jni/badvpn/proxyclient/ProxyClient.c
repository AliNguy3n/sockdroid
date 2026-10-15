/**
 * @file ProxyClient.c
 *
 * @section DESCRIPTION
 *
 * Dispatcher over BSocksClient and BHttpProxyClient.
 */

#include <proxyclient/ProxyClient.h>

int ProxyClient_Init (ProxyClient *o, ProxyType type,
                      BAddr server_addr,
                      const struct BSocksClient_auth_info *auth_info, size_t num_auth_info,
                      const char *username, const char *password,
                      BAddr dest_addr,
                      ProxyClient_handler handler, void *user, BReactor *reactor)
{
    o->type = type;

    switch (type) {
        case PROXY_TYPE_HTTP:
            return BHttpProxyClient_Init(&o->http, server_addr, username, password,
                                         dest_addr, (BHttpProxyClient_handler)handler,
                                         user, reactor);

        case PROXY_TYPE_SOCKS5:
        default:
            return BSocksClient_Init(&o->socks, server_addr, auth_info, num_auth_info,
                                     dest_addr, (BSocksClient_handler)handler,
                                     user, reactor);
    }
}

void ProxyClient_Free (ProxyClient *o)
{
    if (o->type == PROXY_TYPE_HTTP) {
        BHttpProxyClient_Free(&o->http);
    } else {
        BSocksClient_Free(&o->socks);
    }
}

StreamPassInterface * ProxyClient_GetSendInterface (ProxyClient *o)
{
    if (o->type == PROXY_TYPE_HTTP) {
        return BHttpProxyClient_GetSendInterface(&o->http);
    }
    return BSocksClient_GetSendInterface(&o->socks);
}

StreamRecvInterface * ProxyClient_GetRecvInterface (ProxyClient *o)
{
    if (o->type == PROXY_TYPE_HTTP) {
        return BHttpProxyClient_GetRecvInterface(&o->http);
    }
    return BSocksClient_GetRecvInterface(&o->socks);
}
