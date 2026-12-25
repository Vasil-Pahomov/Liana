#ifndef liana_wifi_h
#define liana_wifi_h

#include <Arduino.h>

void wifiSetUp();

void wifiLoop();

bool wifiIsConnected();

// Switches the power save of the WiFi station off (on = true) and back to what it was (on = false).
// In modem sleep the radio listens only at the beacons of the access point, so a packet for the unit waits
// up to a beacon interval, about 100 ms; the LED mapping mode sends a command for every camera frame.
void wifiSetLowLatency(bool on);

// Unique per-unit suffix: the last 3 bytes of the station MAC as 6 uppercase hex digits, e.g. "A1B2C3".
String deviceSuffix();

// mDNS / network host name: MDNS_NAME + "-" + suffix in lowercase, e.g. "liana-a1b2c3" (liana-a1b2c3.local).
String deviceHostName();

#endif
