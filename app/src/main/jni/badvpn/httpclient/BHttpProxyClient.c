/**
 * @file BHttpProxyClient.c
 *
 * @section DESCRIPTION
 *
 * HTTP proxy client implementation using the CONNECT method.
 *
 * Structured after {@link BSocksClient}: a BConnector establishes the TCP connection to
 * the proxy, "control" I/O performs the CONNECT handshake, and once the proxy answers
 * with a 2xx status the control I/O is torn down and the raw connection interfaces are
 * handed to the user.
 */

#include <stddef.h>
#include <stdio.h>
#include <string.h>
#include <limits.h>
#include <inttypes.h>

#include <misc/debug.h>
#include <misc/balloc.h>
#include <misc/byteorder.h>
#include <base/BLog.h>

#include <httpclient/BHttpProxyClient.h>

#include <generated/blog_channel_BHttpProxyClient.h>

#define STATE_CONNECTING 1
#define STATE_SENDING_REQUEST 2
#define STATE_SENT_REQUEST 3
#define STATE_UP 4

static void report_error (BHttpProxyClient *o, int error);
static void init_control_io (BHttpProxyClient *o);
static void free_control_io (BHttpProxyClient *o);
static void init_up_io (BHttpProxyClient *o);
static void free_up_io (BHttpProxyClient *o);
static void connector_handler (BHttpProxyClient *o, int is_error);
static void connection_handler (BHttpProxyClient *o, int event);
static void send_handler_done (BHttpProxyClient *o);
static void recv_handler_done (BHttpProxyClient *o, int data_len);

static const char b64_chars[] =
    "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";

// Returns a NUL terminated base64 string allocated with BAlloc, or NULL on failure.
static char * base64_encode (const char *data, size_t len)
{
    size_t out_len = 4 * ((len + 2) / 3);

    char *out = (char *)BAlloc(out_len + 1);
    if (!out) {
        return NULL;
    }

    size_t i = 0;
    size_t j = 0;
    while (i < len) {
        uint32_t a = (i < len) ? (unsigned char)data[i++] : 0;
        uint32_t b = (i < len) ? (unsigned char)data[i++] : 0;
        uint32_t c = (i < len) ? (unsigned char)data[i++] : 0;
        uint32_t triple = (a << 16) + (b << 8) + c;

        out[j++] = b64_chars[(triple >> 18) & 0x3F];
        out[j++] = b64_chars[(triple >> 12) & 0x3F];
        out[j++] = b64_chars[(triple >> 6) & 0x3F];
        out[j++] = b64_chars[triple & 0x3F];
    }

    switch (len % 3) {
        case 1:
            out[out_len - 2] = '=';
            out[out_len - 1] = '=';
            break;
        case 2:
            out[out_len - 1] = '=';
            break;
    }

    out[out_len] = '\0';

    return out;
}

// Formats the CONNECT authority. IPv6 literals must be bracketed.
static int format_dest (BAddr *addr, char *out, size_t out_size)
{
    BIPAddr ipaddr;
    BAddr_GetIPAddr(addr, &ipaddr);

    char ip_str[BIPADDR_MAX_PRINT_LEN];
    BIPAddr_Print(&ipaddr, ip_str);

    uint16_t port = ntoh16(BAddr_GetPort(addr));

    int res;
    if (addr->type == BADDR_TYPE_IPV6) {
        res = snprintf(out, out_size, "[%s]:%"PRIu16, ip_str, port);
    } else {
        res = snprintf(out, out_size, "%s:%"PRIu16, ip_str, port);
    }

    return (res > 0 && (size_t)res < out_size);
}

// Builds the CONNECT request into o->request. Returns 1 on success.
static int build_request (BHttpProxyClient *o, const char *username, const char *password)
{
    char dest_str[BIPADDR_MAX_PRINT_LEN + 10];
    if (!format_dest(&o->dest_addr, dest_str, sizeof(dest_str))) {
        BLog(BLOG_ERROR, "failed to format destination");
        return 0;
    }

    char *auth_header = NULL;
    if (username && password) {
        size_t cred_len = strlen(username) + 1 + strlen(password);
        char *cred = (char *)BAlloc(cred_len + 1);
        if (!cred) {
            BLog(BLOG_ERROR, "BAlloc failed");
            return 0;
        }
        sprintf(cred, "%s:%s", username, password);

        char *encoded = base64_encode(cred, cred_len);
        BFree(cred);
        if (!encoded) {
            BLog(BLOG_ERROR, "base64_encode failed");
            return 0;
        }

        static const char auth_fmt[] = "Proxy-Authorization: Basic %s\r\n";
        size_t auth_size = sizeof(auth_fmt) + strlen(encoded);
        auth_header = (char *)BAlloc(auth_size);
        if (!auth_header) {
            BFree(encoded);
            BLog(BLOG_ERROR, "BAlloc failed");
            return 0;
        }
        snprintf(auth_header, auth_size, auth_fmt, encoded);
        BFree(encoded);
    }

    const char *auth = auth_header ? auth_header : "";

    // Deliberately no "Connection: close" here: the whole point of CONNECT is that the
    // connection stays open and becomes the tunnel.
    static const char req_fmt[] = "CONNECT %s HTTP/1.1\r\nHost: %s\r\n%s\r\n";

    int needed = snprintf(NULL, 0, req_fmt, dest_str, dest_str, auth);
    if (needed <= 0) {
        if (auth_header) BFree(auth_header);
        BLog(BLOG_ERROR, "snprintf failed");
        return 0;
    }

    o->request = (char *)BAlloc((size_t)needed + 1);
    if (!o->request) {
        if (auth_header) BFree(auth_header);
        BLog(BLOG_ERROR, "BAlloc failed");
        return 0;
    }

    snprintf(o->request, (size_t)needed + 1, req_fmt, dest_str, dest_str, auth);
    o->request_len = (size_t)needed;

    if (auth_header) {
        BFree(auth_header);
    }

    return 1;
}

// Extracts the status code from a NUL terminated response header block.
// Returns -1 if the status line is not understood.
static int parse_status (const char *buf)
{
    if (strncmp(buf, "HTTP/", 5) != 0) {
        return -1;
    }

    const char *p = strchr(buf, ' ');
    if (!p) {
        return -1;
    }

    while (*p == ' ') {
        p++;
    }

    for (int i = 0; i < 3; i++) {
        if (p[i] < '0' || p[i] > '9') {
            return -1;
        }
    }

    return (p[0] - '0') * 100 + (p[1] - '0') * 10 + (p[2] - '0');
}

void report_error (BHttpProxyClient *o, int error)
{
    DEBUGERROR(&o->d_err, o->handler(o->user, error))
}

void init_control_io (BHttpProxyClient *o)
{
    // init receiving
    BConnection_RecvAsync_Init(&o->con);
    o->control.recv_if = BConnection_RecvAsync_GetIf(&o->con);
    StreamRecvInterface_Receiver_Init(o->control.recv_if, (StreamRecvInterface_handler_done)recv_handler_done, o);

    // init sending
    BConnection_SendAsync_Init(&o->con);
    PacketStreamSender_Init(&o->control.send_sender, BConnection_SendAsync_GetIf(&o->con), INT_MAX, BReactor_PendingGroup(o->reactor));
    o->control.send_if = PacketStreamSender_GetInput(&o->control.send_sender);
    PacketPassInterface_Sender_Init(o->control.send_if, (PacketPassInterface_handler_done)send_handler_done, o);
}

void free_control_io (BHttpProxyClient *o)
{
    // free sending
    PacketStreamSender_Free(&o->control.send_sender);
    BConnection_SendAsync_Free(&o->con);

    // free receiving
    BConnection_RecvAsync_Free(&o->con);
}

void init_up_io (BHttpProxyClient *o)
{
    // init receiving
    BConnection_RecvAsync_Init(&o->con);

    // init sending
    BConnection_SendAsync_Init(&o->con);
}

void free_up_io (BHttpProxyClient *o)
{
    // free sending
    BConnection_SendAsync_Free(&o->con);

    // free receiving
    BConnection_RecvAsync_Free(&o->con);
}

void connector_handler (BHttpProxyClient *o, int is_error)
{
    DebugObject_Access(&o->d_obj);
    ASSERT(o->state == STATE_CONNECTING)

    if (is_error) {
        BLog(BLOG_ERROR, "connection to proxy failed");
        goto fail0;
    }

    if (!BConnection_Init(&o->con, BConnection_source_connector(&o->connector), o->reactor, o, (BConnection_handler)connection_handler)) {
        BLog(BLOG_ERROR, "BConnection_Init failed");
        goto fail0;
    }

    BLog(BLOG_DEBUG, "connected to proxy");

    init_control_io(o);

    // send the CONNECT request
    PacketPassInterface_Sender_Send(o->control.send_if, (uint8_t *)o->request, o->request_len);

    o->state = STATE_SENDING_REQUEST;

    return;

fail0:
    report_error(o, BHTTPPROXYCLIENT_EVENT_ERROR);
}

void connection_handler (BHttpProxyClient *o, int event)
{
    DebugObject_Access(&o->d_obj);
    ASSERT(o->state != STATE_CONNECTING)

    if (o->state == STATE_UP && event == BCONNECTION_EVENT_RECVCLOSED) {
        report_error(o, BHTTPPROXYCLIENT_EVENT_ERROR_CLOSED);
        return;
    }

    report_error(o, BHTTPPROXYCLIENT_EVENT_ERROR);
}

void send_handler_done (BHttpProxyClient *o)
{
    DebugObject_Access(&o->d_obj);
    ASSERT(o->state == STATE_SENDING_REQUEST)

    BLog(BLOG_DEBUG, "sent CONNECT request");

    o->state = STATE_SENT_REQUEST;
    o->response_len = 0;

    // Read the response header one byte at a time. The proxy may follow the header
    // immediately with tunnelled data, and reading in blocks would swallow part of it;
    // the raw connection interface handed over on success has no way to give it back.
    StreamRecvInterface_Receiver_Recv(o->control.recv_if, (uint8_t *)o->response, 1);
}

void recv_handler_done (BHttpProxyClient *o, int data_len)
{
    ASSERT(data_len >= 0)
    ASSERT(data_len <= 1)
    DebugObject_Access(&o->d_obj);
    ASSERT(o->state == STATE_SENT_REQUEST)

    o->response_len += data_len;

    // Header block is terminated by CRLFCRLF.
    int complete = (o->response_len >= 4 &&
                    !memcmp(o->response + o->response_len - 4, "\r\n\r\n", 4));

    if (!complete) {
        if (o->response_len >= BHTTPPROXYCLIENT_MAX_RESPONSE) {
            BLog(BLOG_ERROR, "proxy response header too long");
            goto fail;
        }

        StreamRecvInterface_Receiver_Recv(o->control.recv_if, (uint8_t *)o->response + o->response_len, 1);
        return;
    }

    o->response[o->response_len] = '\0';

    int status = parse_status(o->response);
    if (status < 0) {
        BLog(BLOG_ERROR, "malformed proxy response");
        goto fail;
    }

    if (status < 200 || status >= 300) {
        BLog(BLOG_NOTICE, "proxy refused CONNECT with status %d", status);
        goto fail;
    }

    BLog(BLOG_DEBUG, "proxy tunnel established (status %d)", status);

    // Hand the raw connection over to the user.
    free_control_io(o);
    init_up_io(o);

    o->state = STATE_UP;

    o->handler(o->user, BHTTPPROXYCLIENT_EVENT_UP);
    return;

fail:
    report_error(o, BHTTPPROXYCLIENT_EVENT_ERROR);
}

int BHttpProxyClient_Init (BHttpProxyClient *o,
                           BAddr server_addr, const char *username, const char *password,
                           BAddr dest_addr, BHttpProxyClient_handler handler, void *user,
                           BReactor *reactor)
{
    ASSERT(!BAddr_IsInvalid(&server_addr))
    ASSERT(dest_addr.type == BADDR_TYPE_IPV4 || dest_addr.type == BADDR_TYPE_IPV6)
    ASSERT(handler)
    ASSERT(reactor)

    o->dest_addr = dest_addr;
    o->handler = handler;
    o->user = user;
    o->reactor = reactor;
    o->request = NULL;
    o->request_len = 0;
    o->response = NULL;
    o->response_len = 0;

    // Room for the terminating NUL added before parsing.
    o->response = (char *)BAlloc(BHTTPPROXYCLIENT_MAX_RESPONSE + 1);
    if (!o->response) {
        BLog(BLOG_ERROR, "BAlloc failed");
        goto fail0;
    }

    // Built up front so that a failure here is reported synchronously rather than from
    // inside the connector handler.
    if (!build_request(o, username, password)) {
        goto fail1;
    }

    if (!BConnector_Init(&o->connector, server_addr, o->reactor, o, (BConnector_handler)connector_handler)) {
        BLog(BLOG_ERROR, "BConnector_Init failed");
        goto fail1;
    }

    o->state = STATE_CONNECTING;

    DebugError_Init(&o->d_err, BReactor_PendingGroup(o->reactor));
    DebugObject_Init(&o->d_obj);
    return 1;

fail1:
    if (o->request) {
        BFree(o->request);
    }
    BFree(o->response);
fail0:
    return 0;
}

void BHttpProxyClient_Free (BHttpProxyClient *o)
{
    DebugObject_Free(&o->d_obj);
    DebugError_Free(&o->d_err);

    if (o->state != STATE_CONNECTING) {
        if (o->state == STATE_UP) {
            free_up_io(o);
        } else {
            free_control_io(o);
        }

        BConnection_Free(&o->con);
    }

    BConnector_Free(&o->connector);

    if (o->request) {
        BFree(o->request);
    }
    if (o->response) {
        BFree(o->response);
    }
}

StreamPassInterface * BHttpProxyClient_GetSendInterface (BHttpProxyClient *o)
{
    ASSERT(o->state == STATE_UP)
    DebugObject_Access(&o->d_obj);

    return BConnection_SendAsync_GetIf(&o->con);
}

StreamRecvInterface * BHttpProxyClient_GetRecvInterface (BHttpProxyClient *o)
{
    ASSERT(o->state == STATE_UP)
    DebugObject_Access(&o->d_obj);

    return BConnection_RecvAsync_GetIf(&o->con);
}
