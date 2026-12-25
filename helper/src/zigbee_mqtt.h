#ifndef ZIGBEE_MQTT_H
#define ZIGBEE_MQTT_H

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#define ZB_MQTT_PORT 1883

struct zb_mqtt {
    int fd;
    uint16_t port;
    uint32_t deadline, last_tick, partial_at, retry_ms;
    bool ping_pending;
    enum { ZB_MQTT_TCP, ZB_MQTT_CONNACK, ZB_MQTT_SUBACK, ZB_MQTT_READY } phase;
    size_t rx_used, tx_used, tx_sent;
    unsigned char rx[512], tx[320];
};

/* The address is always IPv4 loopback. */
void zb_mqtt_init(struct zb_mqtt *client, uint16_t loopback_port);

/* Call regularly with monotonic milliseconds. A true result reports a fresh vendor
 * KeepAlive timeout on this subscription. NULL credentials disable the observer. */
bool zb_mqtt_tick(struct zb_mqtt *client, uint32_t now, const char *username, const char *password);
void zb_mqtt_close(struct zb_mqtt *client);

#endif
