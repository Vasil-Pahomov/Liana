#include "effects.h"

// Shows the stored LED map on the garland itself (docs/mapping.md, section 9.3), so that a map that is wrong,
// mirrored or turned is seen at once. A band of light crosses the dark garland along each axis of the map,
// then a beam goes once round its axis:
//   red    from left to right for a viewer at the front (+X)
//   green  from that viewer to the back (+Y)
//   blue   from the bottom to the top (+Z)
//   white  from the front to the viewer's right and on round the garland: counter-clockwise for a viewer above
// With a good map each band is a flat slice of the garland that moves evenly, whatever way the wire is laid.
// The effect reads nothing but the positions, so what it shows is what the other effects of the map get.

#define MAPTEST_HALF_WIDTH 20      // from the middle of a band to its edge, in units of the positions
#define MAPTEST_BEAM_HALF_WIDTH 16 // the same of the beam, in units of the azimuth (22.5 degrees)
#define MAPTEST_GAP 12             // a band starts and ends this far outside the garland: a dark pause between the stages
#define MAPTEST_SUBSTEPS 4         // the band moves in steps of 1 / MAPTEST_SUBSTEPS of a unit...
#define MAPTEST_SPEED 6            // ...this many of them a frame: the whole extent of the garland in 3.4 s
#define MAPTEST_BEAM_START 192     // the beam starts at the front

class EffectMapTest : public Effect {
    enum Stage { STAGE_X, STAGE_Y, STAGE_Z, STAGE_BEAM, STAGE_COUNT };

    int stage = STAGE_X;
    int pos = 0; // the middle of the band or of the beam, in steps
    int end = 0; // where the stage ends, in steps
    Color color;

    void startStage(int s) {
        stage = s;
        int from = 0, to = 0;
        switch (stage) {
            case STAGE_X: from = geo->xMin; to = geo->xMax; color = Color(0xFF0000); break;
            case STAGE_Y: from = geo->yMin; to = geo->yMax; color = Color(0x00FF00); break;
            case STAGE_Z: from = 0;         to = geo->zMax; color = Color(0x0000FF); break;
            default:
                // one turn, the azimuth wraps in run()
                pos = MAPTEST_BEAM_START * MAPTEST_SUBSTEPS;
                end = (MAPTEST_BEAM_START + 256) * MAPTEST_SUBSTEPS;
                color = Color(0xFFFFFF);
                return;
        }
        pos = (from - MAPTEST_HALF_WIDTH - MAPTEST_GAP) * MAPTEST_SUBSTEPS;
        end = (to + MAPTEST_HALF_WIDTH + MAPTEST_GAP) * MAPTEST_SUBSTEPS;
    }

public:
    void setUp() override {
        startStage(STAGE_X);
    }

    void run() override {
        // floor for the negative positions before the garland as well
        int at = (pos >= 0 ? pos : pos - (MAPTEST_SUBSTEPS - 1)) / MAPTEST_SUBSTEPS;
        for (int i = 0; i < ledsNum; i++) {
            const LedPos& p = geo->pos[i];
            byte level;
            switch (stage) {
                case STAGE_X: level = geoBand(p.x - at, MAPTEST_HALF_WIDTH); break;
                case STAGE_Y: level = geoBand(p.y - at, MAPTEST_HALF_WIDTH); break;
                case STAGE_Z: level = geoBand(p.z - at, MAPTEST_HALF_WIDTH); break;
                default:      level = geoBand(geoAzimuthDiff(p.az, (uint8_t)at), MAPTEST_BEAM_HALF_WIDTH); break;
            }
            leds[i] = color.brightness(level);
        }

        pos += MAPTEST_SPEED;
        if (pos > end) {
            startStage((stage + 1) % STAGE_COUNT);
        }
    }
};

Effect* createEffectMapTest() { return new EffectMapTest(); }
