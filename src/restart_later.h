#ifndef RESTART_LATER_H
#define RESTART_LATER_H

// Restart of the unit postponed by a few seconds, so that the HTTP response announcing it
// (and the page it redirects to) reaches the browser first.

// schedules the restart; a later call replaces the earlier deadline
void restartLater(unsigned long delayMs);

// drops a scheduled restart
void cancelRestart();

// true between restartLater() and the restart (or cancelRestart())
bool restartPending();

// restarts the unit once the deadline has come; call from loop()
void restartLoop();

#endif
