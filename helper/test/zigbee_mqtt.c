#define _GNU_SOURCE
#include "zigbee_mqtt.h"

#include <assert.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <poll.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <unistd.h>

static const char username[] = "fixture-user";
static const char password[] =
    "fixture-password-fixture-password-fixture-password-fixture-password-fixture-password-fixture-password";
static const char topic[] = "zigbee/system/availability";
static const char timeout_message[] = "{\"online\": false, \"reason\": \"KeepAlive timeout\"}";

static void check(bool condition, const char *reason) {
    if (condition) return;
    fprintf(stderr, "FAIL: %s\n", reason);
    exit(1);
}

static void readable(int fd) {
    struct pollfd event = { .fd = fd, .events = POLLIN };
    assert(poll(&event, 1, 1000) == 1);
    assert(event.revents & POLLIN);
}

static void read_exact(int fd, unsigned char *out, size_t length) {
    while (length) {
        readable(fd);
        ssize_t count = recv(fd, out, length, 0);
        assert(count > 0);
        out += count;
        length -= (size_t)count;
    }
}

static bool tick(struct zb_mqtt *client, uint32_t now) {
    return zb_mqtt_tick(client, now, username, password);
}

static int listener(uint16_t *port) {
    int fd = socket(AF_INET, SOCK_STREAM | SOCK_CLOEXEC, 0);
    struct sockaddr_in addr = {
        .sin_family = AF_INET, .sin_addr = { .s_addr = htonl(INADDR_LOOPBACK) },
    };
    socklen_t length = sizeof addr;
    assert(fd >= 0);
    assert(bind(fd, (const struct sockaddr *)&addr, length) == 0);
    assert(getsockname(fd, (struct sockaddr *)&addr, &length) == 0);
    assert(listen(fd, 4) == 0);
    *port = ntohs(addr.sin_port);
    return fd;
}

static int accept_connect(int server, struct zb_mqtt *client, uint32_t now) {
    assert(!tick(client, now));
    readable(server);
    int peer = accept(server, NULL, NULL);
    int one = 1;
    assert(peer >= 0);
    assert(setsockopt(peer, IPPROTO_TCP, TCP_NODELAY, &one, sizeof one) == 0);
    assert(!tick(client, now + 1));

    unsigned char header[3];
    read_exact(peer, header, sizeof header);
    assert(header[0] == 0x10 && (header[1] & 0x80) && header[2] == 1);
    size_t length = (header[1] & 0x7f) + 128;
    unsigned char connect[256];
    read_exact(peer, connect, length);
    const unsigned char expected[] = {0, 4, 'M', 'Q', 'T', 'T', 4, 0xc2, 0, 20};
    assert(!memcmp(connect, expected, sizeof expected));
    size_t pos = sizeof expected;
    assert(connect[pos] == 0 && connect[pos + 1] > 0 && connect[pos + 1] <= 23);
    pos += 2 + connect[pos + 1];
    assert(pos + 4 + sizeof username - 1 + sizeof password - 1 == length);
    assert(connect[pos] == 0 && connect[pos + 1] == sizeof username - 1);
    assert(!memcmp(connect + pos + 2, username, sizeof username - 1));
    pos += 2 + sizeof username - 1;
    assert(connect[pos] == 0 && connect[pos + 1] == sizeof password - 1);
    assert(!memcmp(connect + pos + 2, password, sizeof password - 1));

    const unsigned char connack[] = {0x20, 2, 0, 0};
    assert(send(peer, connack, sizeof connack, 0) == sizeof connack);
    assert(!tick(client, now + 2));
    assert(!tick(client, now + 3));
    unsigned char subscribe[7 + sizeof topic - 1];
    read_exact(peer, subscribe, sizeof subscribe);
    const unsigned char sub_header[] = {0x82, 5 + sizeof topic - 1, 0, 1, 0, sizeof topic - 1};
    assert(!memcmp(subscribe, sub_header, sizeof sub_header));
    assert(!memcmp(subscribe + sizeof sub_header, topic, sizeof topic - 1));
    assert(subscribe[sizeof subscribe - 1] == 0);
    return peer;
}

static size_t availability(unsigned char *out, bool retained, const char *message) {
    size_t length = strlen(message);
    out[0] = retained ? 0x31 : 0x30;
    out[1] = 2 + sizeof topic - 1 + length;
    out[2] = 0;
    out[3] = sizeof topic - 1;
    memcpy(out + 4, topic, sizeof topic - 1);
    memcpy(out + 4 + sizeof topic - 1, message, length);
    return 4 + sizeof topic - 1 + length;
}

static void write_all(int peer, const unsigned char *data, size_t length) {
    assert(send(peer, data, length, 0) == (ssize_t)length);
}

int main(void) {
    uint16_t port;
    int server = listener(&port);
    struct zb_mqtt client;
    zb_mqtt_init(&client, port);
    const unsigned char suback[] = {0x90, 3, 0, 1, 0};
    const unsigned char ping_response[] = {0xd0, 0};
    unsigned char publish[128], coalesced[384];
    uint32_t now = UINT32_MAX - 100;
    int peer = accept_connect(server, &client, now);
    size_t length = availability(coalesced, false, timeout_message);
    write_all(peer, coalesced, length);
    check(!tick(&client, now + 3), "Zigbee MQTT ignores availability before SUBACK");

    memcpy(coalesced, suback, sizeof suback);
    length = sizeof suback;
    length += availability(coalesced + length, true, timeout_message);
    length += availability(coalesced + length, false, "{\"online\": true}");
    write_all(peer, coalesced, length);
    check(!tick(&client, now + 4), "Zigbee MQTT discards retained availability");

    length = availability(publish, false, timeout_message);
    write_all(peer, publish, 1);
    assert(!tick(&client, now + 5));
    write_all(peer, publish + 1, length - 1);
    assert(tick(&client, now + 6));
    assert(!tick(&client, now + 7));

    // An idle broker still gets a ping on the original connection across clock wrap.
    assert(!tick(&client, now + 4000));
    assert(!tick(&client, now + 8000));
    assert(!tick(&client, now + 10004));
    unsigned char ping[2];
    read_exact(peer, ping, sizeof ping);
    assert(ping[0] == 0xc0 && ping[1] == 0);
    write_all(peer, ping_response, sizeof ping_response);
    assert(!tick(&client, now + 10005));

    // A timeout buffered while the observer was stalled is discarded with the socket.
    write_all(peer, publish, length);
    now += 16000;
    assert(!tick(&client, now));
    close(peer);
    assert(!tick(&client, now + 1));
    struct pollfd pending = { .fd = server, .events = POLLIN };
    assert(poll(&pending, 1, 0) == 0);

    now += 1000;
    peer = accept_connect(server, &client, now);
    memcpy(coalesced, suback, sizeof suback);
    size_t retained = availability(coalesced + sizeof suback, true, timeout_message);
    write_all(peer, coalesced, sizeof suback + retained);
    assert(!tick(&client, now + 4));
    write_all(peer, publish, length);
    assert(tick(&client, now + 5));

    // Loss of the broker also reconnects. An oversized packet closes the connection
    // immediately from its header, without waiting for its advertised body.
    close(peer);
    assert(!tick(&client, now + 6));
    now += 1006;
    peer = accept_connect(server, &client, now);
    const unsigned char oversized[] = {0x30, 0x80, 4};
    write_all(peer, oversized, sizeof oversized);
    assert(!tick(&client, now + 4));
    readable(peer);
    assert(recv(peer, ping, sizeof ping, 0) == 0);
    close(peer);

    now += 2004;
    peer = accept_connect(server, &client, now);
    assert(!zb_mqtt_tick(&client, now + 4, NULL, NULL));
    readable(peer);
    assert(recv(peer, ping, sizeof ping, 0) == 0);
    zb_mqtt_close(&client);
    close(peer);
    close(server);
    puts("zigbee MQTT loopback wire, freshness and reconnect passed");
    return 0;
}
