/**
 * @file tun2socks_proxy.c
 *
 * @section DESCRIPTION
 *
 * Implementation of proxy type name parsing for tun2socks.
 */

#include <strings.h>

#include <tun2socks/tun2socks_proxy.h>

int parse_proxy_type (const char *proxy_type_str, ProxyType *out_type)
{
    if (!proxy_type_str) {
        *out_type = PROXY_TYPE_SOCKS5;
        return 1;
    }

    if (!strcasecmp(proxy_type_str, "socks5") || !strcasecmp(proxy_type_str, "socks")) {
        *out_type = PROXY_TYPE_SOCKS5;
        return 1;
    }

    if (!strcasecmp(proxy_type_str, "http")) {
        *out_type = PROXY_TYPE_HTTP;
        return 1;
    }

    return 0;
}
