#ifndef MQTT_H
#define MQTT_H

// sets the client up from the settings; call once at start. An empty host keeps MQTT off.
void mqttSetup();

// drops the connection and reconnects with the current settings (or stays off when the host is empty);
// call after the MQTT settings have changed
void mqttApplySettings();

// keeps the connection, reconnecting every MQTT_CONNECT_INTERVAL; call from loop()
void mqttRun();

#endif