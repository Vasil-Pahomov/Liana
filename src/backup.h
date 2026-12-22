#ifndef BACKUP_H
#define BACKUP_H

// A copy of what the user has put into the unit, config.json and the LED map, outside the file system.
//
// Both files share the file system with the web pages, so uploading its image (uploadfs, deploy.bat) erases
// them. No upload touches the place of the copy: the EEPROM sector of ESP8266 (4096 bytes, nothing else here
// uses it), the NVS partition of ESP32 (WiFi keeps its password there too). Only erasing the whole chip does.
//
// The files stay the master, the copy follows them. It is used only when there is no readable config.json,
// which is why data/ must not have one: a config.json in the image would win over the user's settings.
// A map too large for the copy is left out of it (on ESP8266 from about 440 LEDs on), the settings never are.

// Loads the settings at the start of the firmware; the file system is mounted already. Without a config.json
// it brings the settings and the map back from the copy, or, when there is none, saves the defaults.
void backupBegin();

// Makes the copy match the files; called after each change of them. Writes only when something differs, and
// does nothing without a config.json: the copy may be all that is left then.
void backupUpdate();

// Leaves the copy alone until the restart: the file system is about to be overwritten. If the upload breaks off,
// a save after it would find a file system without the map and take the map out of the copy as well.
void backupFreeze();

#endif
