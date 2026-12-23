package io.freemytv;

/** Shared by the catalogue, search, quick panels and TV guide. Artwork keeps its own colours. */
final class LauncherPalette {
    static final LauncherPalette LIGHT = new LauncherPalette(false);
    static final LauncherPalette DARK = new LauncherPalette(true);
    final boolean dark;
    final int background, ink, text, muted, surface, tile, edge, selected, onSelected;

    private LauncherPalette(boolean dark) {
        this.dark = dark;
        background = dark ? 0xff000000 : 0xffffffff;
        ink = dark ? 0xfffafafa : 0xff161616;
        text = dark ? 0xffdedee2 : 0xff454545;
        muted = dark ? 0xffbcbcc3 : 0xff595959;
        surface = dark ? 0xff29292d : 0xffeaeaec;
        tile = dark ? 0xff1e1e21 : 0xffffffff;
        edge = dark ? 0x38ffffff : 0x24161616;
        selected = dark ? 0xffffffff : 0xff080808;
        onSelected = dark ? 0xff101010 : 0xffffffff;
    }

    static LauncherPalette of(boolean dark) { return dark ? DARK : LIGHT; }
}
