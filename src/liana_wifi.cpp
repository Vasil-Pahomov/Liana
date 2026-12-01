#include <DNSServer.h>
#include <PersWiFiManager.h>
#if defined(ESP8266)
#include <ESP8266mDNS.h>
#elif defined(ESP32)
#include <ESPmDNS.h>
#else
#error "Unsupported board class"
#endif

#include "liana_wifi.h"
#include "web.h"
#include "websocket.h"
#include "config.h"


DNSServer dnsServer;
PersWiFiManager persWM(webServer, dnsServer);
bool _wifiConnected = false;

//last 3 bytes of the factory station MAC, in the order they are printed (AA:BB:CC:A1:B2:C3 -> A1B2C3);
//read from the chip, so it is available before WiFi is started
String deviceSuffix()
{
#if defined(ESP8266)
  uint32_t id = ESP.getChipId() & 0xFFFFFF; // already MAC[3..5] as one big-endian number
#else
  uint64_t mac = ESP.getEfuseMac();       // MAC[0] is the lowest byte
  uint32_t id = ((uint32_t)((mac >> 24) & 0xFF) << 16) |
                ((uint32_t)((mac >> 32) & 0xFF) << 8) |
                 (uint32_t)((mac >> 40) & 0xFF);
#endif
  char buf[8];
  snprintf(buf, sizeof(buf), "%06X", (unsigned)id);
  return String(buf);
}

String deviceHostName()
{
  String name = String(MDNS_NAME) + "-" + deviceSuffix();
  name.toLowerCase();
  return name;
}

//SSID of the setup access point: WIFI_AP_SSID + "-" + suffix, so that several units don't clash
static String apSsid()
{
  return String(WIFI_AP_SSID) + "-" + deviceSuffix();
}

void wifiSetUp()
{
  Serial.println("Wifi is configuring");

  persWM.onConnect([]() {
    Serial.print("Connected, local IP:");
    Serial.println(WiFi.localIP());
    _wifiConnected = true;
  });
  persWM.onAp([](){
    Serial.println("AP MODE");
  });

  //sets network name for AP mode
  String ssid = apSsid();
  Serial.print("AP SSID: "); Serial.println(ssid);
  persWM.setApCredentials(ssid);

  //make connecting/disconnecting non-blocking
  persWM.setConnectNonBlock(true);

  WiFi.persistent(true);

  //the same name for DHCP (router's client list) and mDNS; must be set before connecting
  String host = deviceHostName();
#if defined(ESP8266)
  WiFi.hostname(host);
#else
  WiFi.setHostname(host.c_str());
#endif

  //in non-blocking mode, program will continue past this point without waiting
  persWM.begin();

  Serial.print("mDNS name: "); Serial.print(host); Serial.println(".local");
  if (MDNS.begin(host.c_str())) {
    //the LED mapper app finds the units by this service (docs/mapping.md 2.3): _liana._tcp, the instance
    //name is the host name; ArduinoOTA.begin(), which restarts mDNS under the same name, keeps it
    MDNS.addService("liana", "tcp", HTTP_PORT);
    MDNS.addServiceTxt("liana", "tcp", "ws", String(WS_PORT).c_str());
    MDNS.addServiceTxt("liana", "tcp", "api", String(MAP_API_VERSION).c_str());
  } else {
    Serial.println("Error starting MDNS");
  }

  webSetup();
  wsSetup();
  Serial.println("Wifi configured");
}

void wifiSetLowLatency(bool on)
{
  static bool active = false;
  if (on == active) return; //a second "on" would save "no sleep" as the mode to return to
  active = on;
#if defined(ESP8266)
  static WiFiSleepType_t saved = WIFI_MODEM_SLEEP;
  if (on) {
    saved = WiFi.getSleepMode();
    WiFi.setSleepMode(WIFI_NONE_SLEEP);
  } else {
    WiFi.setSleepMode(saved);
  }
#else
  static wifi_ps_type_t saved = WIFI_PS_MIN_MODEM;
  if (on) {
    saved = WiFi.getSleep();
    WiFi.setSleep(false);
  } else {
    WiFi.setSleep(saved);
  }
#endif
}

void wifiLoop()
{
#if defined(ESP8266)
  //The ESP8266 responder answers queries only from here (the ESP32 one runs in a task of its own). Until now
  //it worked as a side effect of ArduinoOTA.handle(), which calls it too.
  MDNS.update();
#endif
  persWM.handleWiFi();
  webServer.handleClient();
  wsRun();
  dnsServer.processNextRequest();
}

bool wifiIsConnected()
{
  return _wifiConnected;
}
