package app.movy.shell;

/**
 * Design tokens shared by the Island, Settings, chooser and error panel (colours mirror values/movy_colors.xml;
 * Canvas code and views read these constants). Radii are dp, spring values are physics parameters.
 */
final class UiTokens {
    private UiTokens() {}

    // ---- Movie Player design system, Theatre (dark) theme ----
    // The screen is the light source: near-black grounds, one red (projector: play / live / selected), one lime
    // (phosphor: progress / on / focus), ink for text, glass and rim for chrome. Names follow the system's tokens.json.
    static final int MP_VOID = 0xFF050506;
    static final int MP_SURFACE = 0xFF0B0B0E;
    static final int MP_SURFACE_RAISED = 0xFF1A1A1F;
    static final int MP_SURFACE_OVERLAY = 0xFF24242B;
    static final int MP_GLASS_STRONG = 0xB81C1C22;      // rgba(28,28,34,0.72)
    static final int MP_RIM = 0x1FFFFFFF;                // rgba(255,255,255,0.12)
    static final int MP_LINE = 0x14FFFFFF;               // rgba(255,255,255,0.08)
    static final int MP_INK = 0xFFF5F5F7;
    static final int MP_INK_MUTED = 0xFFA1A1AA;
    static final int MP_INK_FAINT = 0xFF8A8A94;
    static final int MP_PROJECTOR = 0xFFE5192E;
    static final int MP_PROJECTOR_TEXT = 0xFFFF4D5E;
    static final int MP_PHOSPHOR = 0xFFD6FF3C;
    static final int MP_MARQUEE = 0xFFFFFFFF;
    static final int MP_FOCUS_RING = 0xFFD6FF3C;
    static final int MP_POSITIVE = 0xFF5CC8FF;
    static final int MP_WARNING = 0xFFFFB020;

    // ---- colours: the shell's roles mapped onto the system ----
    static final int BLACK = MP_VOID;
    static final int WHITE = MP_INK;
    static final int SURFACE = MP_SURFACE_RAISED;      // sheets and panels
    static final int CARD = MP_SURFACE_OVERLAY;        // grouped rows inside a panel
    static final int SEPARATOR = 0xFF2E2E36;           // line over surface-overlay, made opaque
    static final int LABEL_SECONDARY = MP_INK_MUTED;
    static final int LABEL_ISLAND = MP_INK;
    static final int HAIRLINE = MP_RIM;
    /** The accent of tappable text and primary buttons: marquee (white pill, black text), never iOS blue. */
    static final int BLUE = MP_MARQUEE;
    /** Switch on: the track floods phosphor. */
    static final int GREEN = MP_PHOSPHOR;
    static final int RED = MP_PROJECTOR_TEXT;
    static final int SWITCH_OFF = MP_SURFACE_OVERLAY;
    static final int SCRIM = 0x8C000000;
    /** Positive is blue, never green, so it never relies on hue against red. Status always comes with a word. */
    static final int HEALTH_UP = MP_POSITIVE;
    static final int HEALTH_SLOW = MP_WARNING;
    static final int HEALTH_DOWN = MP_PROJECTOR_TEXT;
    static final int HEALTH_UNKNOWN = MP_INK_FAINT;
    // Icons take text colour, never a hue: every settings badge is a raised square with an ink glyph.
    static final int BADGE_BLUE = MP_SURFACE_OVERLAY;
    static final int BADGE_GREEN = MP_SURFACE_OVERLAY;
    static final int BADGE_ORANGE = MP_SURFACE_OVERLAY;
    static final int BADGE_PURPLE = MP_SURFACE_OVERLAY;
    static final int BADGE_GREY = MP_SURFACE_OVERLAY;
    static final int BADGE_RED = MP_SURFACE_OVERLAY;

    // ---- Island geometry (dp) ----
    static final float CAPSULE_W = 7;
    static final float CAPSULE_H = 64;
    static final float SLIVER_W = 2;
    static final float ISLAND_INSET = 6;
    static final float ISLAND_W = 84;
    static final float ISLAND_CORNER = 30;
    static final float TILE = 44;
    static final float TILE_CORNER = 10;   // radius-sm
    static final float BUBBLE = 44;

    // ---- panel geometry (dp) ----
    static final float PANEL_W = 420;
    static final float PANEL_MARGIN = 20;
    static final float PANEL_CORNER = 24;  // radius-lg: glass panels
    static final float GROUP_CORNER = 16;  // radius-md: cards inside a panel
    static final float ROW_MIN = 44;
    static final float BADGE = 29;
    static final float BADGE_CORNER = 6;   // radius-xs
    static final float SEPARATOR_INSET = 56;
    static final float BUTTON_CORNER = 999; // radius-pill: every button is a pill
    static final float SWITCH_W = 51;
    static final float SWITCH_H = 31;

    // ---- form factors ----
    /** Overscan-safe margins on TV (dp): nothing interactive is drawn closer to the screen edge. */
    static final float TV_SAFE_H = 48;
    static final float TV_SAFE_V = 27;
    /** Text and tile scale for 10-foot viewing. */
    static final float TV_SCALE = 1.25f;
    /** Phones: smallest width below this many dp. */
    static final int COMPACT_MAX_SW_DP = 600;

    static boolean isCompact(int smallestWidthDp) {
        return smallestWidthDp < COMPACT_MAX_SW_DP;
    }

    /** Sheet height as a share of the available height: a bottom sheet never covers the whole screen. */
    static final float SHEET_MAX_FRACTION = 0.9f;

    static int sheetHeight(int availableHeightPx) {
        return Math.round(availableHeightPx * SHEET_MAX_FRACTION);
    }

    // ---- springs: stiffness, damping ratio ----
    static final float EXPAND_STIFFNESS = 380f;
    static final float EXPAND_DAMPING = 0.78f;
    static final float COLLAPSE_STIFFNESS = 500f;
    static final float COLLAPSE_DAMPING = 0.9f;
    static final float PRESS_STIFFNESS = 900f;
    static final float PRESS_DAMPING = 0.7f;
    static final float SOFT_STIFFNESS = 420f;
    static final float SOFT_DAMPING = 0.82f;
    static final float PANEL_STIFFNESS = 320f;
    static final float PANEL_DAMPING = 0.86f;

    // ---- timing (ms) ----
    static final long BUBBLE_DELAY_MS = 70;

    /** Collapsed Island capsule on touch devices: red so it is noticed (blends to black as it expands). */
    static final int ISLAND_IDLE = MP_PROJECTOR;
    /** Attention wiggle of the collapsed capsule (touch devices only). */
    static final long NUDGE_EVERY_MS = 10_000;
    static final long NUDGE_DURATION_MS = 520;
    /** Peak sideways travel of the wiggle, in dp. */
    static final float NUDGE_AMPLITUDE_DP = 3.5f;
    static final long TILE_STAGGER_MS = 25;
    static final float CONTENT_START = 0.6f;
    static final float PRESS_SCALE = 0.92f;
    static final float INACTIVE_SCALE = 0.94f;
}
