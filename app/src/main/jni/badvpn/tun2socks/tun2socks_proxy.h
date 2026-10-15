/**
 * @file tun2socks_proxy.h
 *
 * @section DESCRIPTION
 *
 * Mapping from the --proxy-type command line value to a ProxyType.
 */

#ifndef BADVPN_TUN2SOCKS_PROXY_H
#define BADVPN_TUN2SOCKS_PROXY_H

#include <proxyclient/ProxyClient.h>

/**
 * Parses a proxy type name.
 *
 * @param proxy_type_str "socks5" or "http", case insensitive. NULL selects SOCKS5.
 * @param out_type set to the parsed type on success
 * @return 1 on success, 0 if the name is not recognized
 */
int parse_proxy_type (const char *proxy_type_str, ProxyType *out_type);

#endif
