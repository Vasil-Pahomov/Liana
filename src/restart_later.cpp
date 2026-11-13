#include <Arduino.h>
#include "restart_later.h"
#include "timeutil.h"

static bool pending = false;
static unsigned long restartAtMs = 0;

void restartLater(unsigned long delayMs)
{
    pending = true;
    restartAtMs = millis() + delayMs;
    Serial.printf("Restart in %lu ms\n", delayMs);
}

void cancelRestart()
{
    if (pending) Serial.println(F("Restart cancelled"));
    pending = false;
}

bool restartPending()
{
    return pending;
}

void restartLoop()
{
    if (!pending || !timeReached(restartAtMs)) return;
    Serial.println(F("Restarting"));
    Serial.flush();
    ESP.restart();
}
