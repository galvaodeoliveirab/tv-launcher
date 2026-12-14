package io.freemytv;

import java.util.Locale;

/** Shared by the shelf and grid. No package whitelist is required for a usable card. */
final class MonoMask {
    static final int AUTO = 0, TWITCH = 1, MERCADO = 2, YOUTUBE = 3, STREMIO = 4, PREMIERE = 5;
    private MonoMask() {}

    static int style(String pkg, String label) {
        String p = pkg == null ? "" : pkg.toLowerCase(Locale.ROOT);
        String name = label == null ? "" : label.toLowerCase(Locale.ROOT).trim();
        if (p.startsWith("tv.twitch.") || p.startsWith("com.twitch.") || name.equals("twitch")) return TWITCH;
        if (p.equals("com.mercadolibre.android.mplay_tv") || name.contains("mercado play")
                || name.equals("mercadoplay")) return MERCADO;
        if (p.equals("com.google.android.youtube.tv") || p.equals("com.amazon.firetv.youtube")
                || name.equals("youtube")) return YOUTUBE;
        if (p.startsWith("com.stremio.") || name.equals("stremio")) return STREMIO;
        if (name.equals("premiere")) return PREMIERE;
        return AUTO;
    }

    private static int opacity(int v, int low, int high) {
        return Math.max(0, Math.min(255,(v-low)*255/(high-low)));
    }

    // The button can occupy a different part of a trimmed mark and a TV banner.
    // Locate its actual right edge, leaving the white triangle transparent.
    private static int playRight(int[] pixels, int w) {
        int right = -1;
        for (int i=0; i<pixels.length; i++) {
            int p = pixels[i];
            if ((p>>>24)>4 && (p>>16&255)-(p>>8&255)>80) right=Math.max(right,i%w);
        }
        return right;
    }

    // Supplied TV banners use overlapping inks. Turning every non-background colour white
    // would fill the countershapes of the Twitch lettering and both play triangles.
    static boolean separate(int[] pixels, int w, int h, int style) {
        if (style == AUTO) return lift(pixels,w,h);
        if (w<=0 || h<=0 || pixels.length!=w*h) return false;
        int solid=0;
        int base = pixels[0];
        int playEnd = style == YOUTUBE ? playRight(pixels,w) : -1;
        int background = (base>>>24)==0 ? 0 : Math.min(200,base>>8&255);
        boolean yellow = (base>>16 & 255)>190 && (base>>8 & 255)>160 && (base & 255)<125;
        if (style == MERCADO && !yellow) return lift(pixels,w,h);
        for (int i=0; i<pixels.length; i++) {
            int p=pixels[i], r=p>>16&255, g=p>>8&255, b=p&255;
            int a;
            switch (style) {
                case PREMIERE:
                    // Decorative corner brackets are not part of this wordmark.
                    a= i/w<h/4 || i/w>=3*h/4 ? 0 : opacity(Math.min(r,Math.min(g,b)),110,230);
                    break;
                case TWITCH:
                    a=opacity(Math.min(r,Math.min(g,b)),90,234);
                    break;
                case MERCADO:
                    // Dark-blue lettering and hand contours on yellow. Omit the separate promo badge.
                    a=i/w>=h*2/3 ? 0 : 255-opacity((r+g)/2,64,218);
                    break;
                case STREMIO:
                    a=(i%w)<w*.30f ? opacity(b,68,193)*(255-opacity(g,117,242))/255
                            : opacity(g,42,213);
                    break;
                case YOUTUBE:
                    // Pixels are straight ARGB. Keep the original edge coverage
                    // when recolouring both the lettering and the red button.
                    int ink = i%w <= playEnd ? Math.max(0,r-g) : opacity(g,background,255);
                    a = ((p>>>24)*ink+127)/255;
                    break;
                default: return false;
            }
            pixels[i]=(a<<24)|0xffffff;
            if (a>127) solid++;
        }
        return solid>pixels.length/125 && solid<pixels.length/2;
    }

    private static int delta(int pixel, int r, int g, int b) {
        return Math.max(Math.abs((pixel >> 16 & 255)-r), Math.max(Math.abs((pixel >> 8 & 255)-g),
                Math.abs((pixel & 255)-b)));
    }

    /**
     * Lift an unknown app's mark from a plain banner in place. Reject artwork, flat rectangles
     * and low contrast icons so a readable name can take their place. Keep soft alpha on edges.
     */
    static boolean lift(int[] pixels, int w, int h) {
        if (w < 12 || h < 12 || pixels.length != w*h) return false;
        int r = 0, g = 0, b = 0, count = 0;
        int band = Math.max(1, h/36);
        for (int y=0; y<h; y++) {
            for (int x=0; x<w; x++) {
                if (x>=band && x<w-band && y>=band && y<h-band) continue;
                int p = pixels[y*w+x];
                r += p >> 16 & 255;
                g += p >> 8 & 255;
                b += p & 255;
                count++;
            }
        }
        r /= count;
        g /= count;
        b /= count;
        int noise = 0, peak = 0;
        int[] histogram = new int[256];
        for (int y=0; y<h; y++) {
            for (int x=0; x<w; x++) {
                int d = delta(pixels[y*w+x], r,g,b);
                if (x<band || x>=w-band || y<band || y>=h-band) noise += d;
                histogram[d]++;
            }
        }
        noise /= count;
        if (noise > 21) return false;
        int sum = 0;
        for (int i=255; i>0; i--) {
            sum += histogram[i];
            if (sum > pixels.length/100) { peak=i; break; }
        }
        int threshold = Math.max(16,noise*3);
        if (peak < threshold+50) return false;
        int left=w, right=-1, top=h, bottom=-1, solid=0, low=0;
        for (int y=0; y<h; y++) {
            for (int x=0; x<w; x++) {
                int i=y*w+x;
                int v=delta(pixels[i],r,g,b);
                int a=Math.max(0,Math.min(255,(v-threshold)*300/(peak-threshold)));
                pixels[i] = (a << 24) | 0xffffff;
                if (a<=127) {
                    if (a>16) low++;
                    continue;
                }
                left=Math.min(left,x);
                right=Math.max(right,x);
                top=Math.min(top,y);
                bottom=Math.max(bottom,y);
                solid++;
            }
        }
        int box=(right-left+1)*(bottom-top+1);
        return solid>pixels.length/100 && solid<pixels.length*.50f && low<solid
                && left>=band && top>=band && right<w-band && bottom<h-band
                && solid < box*.79f && solid > box*.13f;
    }
}

