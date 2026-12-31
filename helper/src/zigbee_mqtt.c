#define _GNU_SOURCE
#include "zigbee_mqtt.h"

#include <errno.h>
#include <netinet/in.h>
#include <poll.h>
#include <stdio.h>
#include <string.h>
#include <sys/socket.h>
#include <unistd.h>

#define ACK_MS 5000u
#define PING_INTERVAL_MS 10000u
#define RETRY_MIN_MS 1000u
#define RETRY_MAX_MS 30000u
#define CREDENTIAL_MAX 128u

static const char topic[] = "zigbee/system/availability";
static const char timeout_message[] = "{\"online\": false, \"reason\": \"KeepAlive timeout\"}";

static bool due(uint32_t now, uint32_t deadline) {
    return (int32_t)(now - deadline) >= 0;
}

void zb_mqtt_init(struct zb_mqtt *client, uint16_t loopback_port) {
    memset(client, 0, sizeof *client);
    client->fd = -1;
    client->port = loopback_port;
}

void zb_mqtt_close(struct zb_mqtt *client) {
    if (client->fd >= 0) close(client->fd);
    zb_mqtt_init(client, client->port);
}

static bool retry(struct zb_mqtt *client, uint32_t now) {
    uint32_t delay = client->retry_ms ? client->retry_ms * 2 : RETRY_MIN_MS;
    if (delay > RETRY_MAX_MS) delay = RETRY_MAX_MS;
    zb_mqtt_close(client);
    client->retry_ms = delay;
    client->deadline = now + delay;
    return false;
}

static unsigned char *mqtt_string(unsigned char *out, const char *value, size_t length) {
    *out++ = length >> 8;
    *out++ = length & 0xff;
    memcpy(out, value, length);
    return out + length;
}

static int start(struct zb_mqtt *client, uint32_t now, const char *username, const char *password) {
    size_t user_len = strnlen(username, CREDENTIAL_MAX + 1);
    size_t pass_len = strnlen(password, CREDENTIAL_MAX + 1);
    if (!user_len || user_len > CREDENTIAL_MAX || pass_len > CREDENTIAL_MAX) return -1;
    char id[24];
    int id_len = snprintf(id, sizeof id, "paneldzb%ld", (long)getpid());
    if (id_len < 0 || (size_t)id_len >= sizeof id) return -1;

    struct sockaddr_in addr = {
        .sin_family = AF_INET,
        .sin_port = htons(client->port),
        .sin_addr = { .s_addr = htonl(INADDR_LOOPBACK) },
    };
    client->fd = socket(AF_INET, SOCK_STREAM | SOCK_NONBLOCK | SOCK_CLOEXEC, 0);
    if (client->fd < 0) return -1;
    if (connect(client->fd, (const struct sockaddr *)&addr, sizeof addr) < 0 && errno != EINPROGRESS)
        return -1;
    client->deadline = now + ACK_MS;
    client->phase = ZB_MQTT_TCP;

    // MQTT 3.1.1, username and password, clean session, 20-second keepalive.
    const unsigned char connect_header[] = {0, 4, 'M', 'Q', 'T', 'T', 4, 0xc2, 0, 20};
    size_t remaining = sizeof connect_header + 6 + (size_t)id_len + user_len + pass_len;
    unsigned char *out = client->tx;
    *out++ = 0x10;
    if (remaining >= 128) *out++ = (remaining & 0x7f) | 0x80;
    *out++ = remaining >= 128 ? remaining >> 7 : remaining;
    memcpy(out, connect_header, sizeof connect_header);
    out += sizeof connect_header;
    out = mqtt_string(out, id, (size_t)id_len);
    out = mqtt_string(out, username, user_len);
    out = mqtt_string(out, password, pass_len);
    client->tx_used = (size_t)(out - client->tx);
    return 0;
}

enum packet_result { PACKET_INVALID, PACKET_OK, PACKET_TIMEOUT };

static enum packet_result receive_packet(struct zb_mqtt *client, uint32_t now,
        unsigned char type, const unsigned char *body, size_t length) {
    if (client->phase == ZB_MQTT_CONNACK && type == 0x20) {
        if (length != 2 || body[0] || body[1]) return PACKET_INVALID;
        // One SUBSCRIBE, packet ID 1, requested QoS 0.
        const unsigned char subscribe_header[] = {0x82, 5 + sizeof topic - 1, 0, 1};
        memcpy(client->tx, subscribe_header, sizeof subscribe_header);
        unsigned char *end = mqtt_string(client->tx + sizeof subscribe_header, topic, sizeof topic - 1);
        *end++ = 0;
        client->tx_used = (size_t)(end - client->tx);
        client->phase = ZB_MQTT_SUBACK;
        return PACKET_OK;
    }
    if (client->phase == ZB_MQTT_SUBACK && type == 0x90) {
        if (client->tx_used || length != 3 || body[0] || body[1] != 1 || body[2])
            return PACKET_INVALID;
        client->phase = ZB_MQTT_READY;
        client->retry_ms = 0;
        client->deadline = now + PING_INTERVAL_MS;
        return PACKET_OK;
    }
    if (client->phase == ZB_MQTT_READY && client->ping_pending && !client->tx_used && type == 0xd0) {
        if (length) return PACKET_INVALID;
        client->ping_pending = false;
        client->deadline = now + PING_INTERVAL_MS;
        return PACKET_OK;
    }
    if ((client->phase != ZB_MQTT_READY && client->phase != ZB_MQTT_SUBACK) ||
            (type != 0x30 && type != 0x31) || length < 2)
        return PACKET_INVALID;

    size_t topic_len = (size_t)body[0] * 256 + body[1];
    if (!topic_len || topic_len > length - 2) return PACKET_INVALID;
    if (client->phase == ZB_MQTT_READY && type == 0x30 && topic_len == sizeof topic - 1 &&
            !memcmp(body + 2, topic, topic_len) &&
            length - 2 - topic_len == sizeof timeout_message - 1 &&
            !memcmp(body + 2 + topic_len, timeout_message, sizeof timeout_message - 1))
        return PACKET_TIMEOUT;
    return PACKET_OK;
}

static enum packet_result read_packets(struct zb_mqtt *client, uint32_t now) {
    ssize_t count = recv(client->fd, client->rx + client->rx_used,
        sizeof client->rx - client->rx_used, 0);
    if (count < 0 && (errno == EAGAIN || errno == EWOULDBLOCK || errno == EINTR)) return PACKET_OK;
    if (count <= 0) return PACKET_INVALID;
    if (!client->rx_used) client->partial_at = now;
    client->rx_used += (size_t)count;
    size_t consumed = 0;
    enum packet_result result = PACKET_OK;
    while (client->rx_used - consumed >= 2) {
        const unsigned char *packet = client->rx + consumed;
        size_t available = client->rx_used - consumed;
        size_t length = packet[1] & 0x7f;
        size_t header = 2;
        // The receive cap allows at most two bytes of remaining-length encoding.
        if (packet[1] & 0x80) {
            if (available < 3) break;
            if (!packet[2] || packet[2] & 0x80) return PACKET_INVALID;
            length += (size_t)packet[2] * 128;
            header++;
        }
        if (header + length > sizeof client->rx) return PACKET_INVALID;
        if (header + length > available) break;
        enum packet_result received = receive_packet(client, now, packet[0], packet + header, length);
        if (received == PACKET_INVALID) return received;
        if (received == PACKET_TIMEOUT) result = received;
        consumed += header + length;
    }
    if (consumed) {
        client->rx_used -= consumed;
        memmove(client->rx, client->rx + consumed, client->rx_used);
        client->partial_at = now;
    }
    return result;
}

bool zb_mqtt_tick(struct zb_mqtt *client, uint32_t now, const char *username, const char *password) {
    if (!username || !password) {
        zb_mqtt_close(client);
        return false;
    }
    if (client->fd < 0) {
        if (client->retry_ms && !due(now, client->deadline)) return false;
        if (start(client, now, username, password)) return retry(client, now);
    } else if (due(now, client->last_tick + ACK_MS) ||
               (client->rx_used && due(now, client->partial_at + ACK_MS))) {
        // The observer stalled or an incomplete message outlived its freshness window.
        return retry(client, now);
    }
    client->last_tick = now;
    if (due(now, client->deadline)) {
        if (client->phase != ZB_MQTT_READY || client->ping_pending) return retry(client, now);
        client->tx[0] = 0xc0;
        client->tx[1] = 0;
        client->tx_used = 2;
        client->ping_pending = true;
        client->deadline = now + ACK_MS;
    }
    if (client->phase == ZB_MQTT_TCP) {
        struct pollfd connection = { .fd = client->fd, .events = POLLOUT };
        int ready = poll(&connection, 1, 0);
        if (!ready || (ready < 0 && errno == EINTR)) return false;
        int error;
        socklen_t error_len = sizeof error;
        if (ready < 0 || !(connection.revents & POLLOUT) ||
            getsockopt(client->fd, SOL_SOCKET, SO_ERROR, &error, &error_len) || error)
            return retry(client, now);
        client->phase = ZB_MQTT_CONNACK;
    }
    if (client->tx_used) {
        ssize_t count = send(client->fd, client->tx + client->tx_sent,
            client->tx_used - client->tx_sent, MSG_NOSIGNAL);
        if (count < 0 && (errno == EAGAIN || errno == EWOULDBLOCK || errno == EINTR)) return false;
        if (count <= 0) return retry(client, now);
        client->tx_sent += (size_t)count;
        if (client->tx_sent < client->tx_used) return false;
        memset(client->tx, 0, client->tx_used);
        client->tx_used = client->tx_sent = 0;
    }
    enum packet_result packet = read_packets(client, now);
    if (packet == PACKET_INVALID) return retry(client, now);
    return packet == PACKET_TIMEOUT;
}
