package io.freemytv;

import android.content.Context;
import android.graphics.*;

/** TV Launcher keeps one quiet surface from the clock through the catalogue. */
final class Mono {
    static final int PAPER = 0xfff8f8f8, INK = 0xff161616, WHITE = 0xffffffff;
    final FlipClock flip = Prefs.flipClock() ? new FlipClock() : null;
    private final Context context;
    private final float k;
    private final Paint ink = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Paint clock, date, temperature, condition, cue, info, console;
    private final float pairOffset, clockCenter;
    private static final float CLOCK_BASE = 470, WEATHER_Y = 548, WEATHER_SYMBOL = 32;
    private final String shortcuts = "pt".equals(Ui.language) ? "Central de controle" : "Control center";
    private final Paint pen = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Shader sheen, glow, rim;
    private final boolean pt = "pt".equals(Ui.language);
    private final String explore = pt ? "Explorar" : "Explore";
    private final String controls = pt ? "Apps e entradas" : "Apps and inputs";
    private final String home = pt ? "Início" : "Home";
    private String weather = "", forecast = "", symbol, day = "", lastDate;
    private float weatherStart, weatherIcon, temperatureWidth;
    private HomeData.Weather lastWeather;
    private int lastPrefs = -1;

    Mono(Context context, float k) {
        this.context = context;
        this.k = k;
        Shader.TileMode clamp = Shader.TileMode.CLAMP;
        sheen = new LinearGradient(-48,-63,-28,64,
                new int[]{0x42ffffff,0x1effffff,0x09ffffff,0x19ffffff},
                new float[]{0,.21f,.74f,1},clamp);
        rim = new LinearGradient(-40,-68,32,69,new int[]{0xc9ffffff,0x3fffffff,0x20ffffff,0x86ffffff},
                new float[]{0,.23f,.70f,1},clamp);
        glow = new RadialGradient(0,0,1,new int[]{0x56000000,0x22000000,0x00000000},
                new float[]{0,.49f,1},clamp);
        clock = Ui.numbers(Ui.displayBold, 218, INK);
        clock.setLetterSpacing(-.038f);
        clock.setTextAlign(Paint.Align.CENTER);
        pairOffset = clock.measureText("00")*.5f + 28;
        clockCenter = CLOCK_BASE - Ui.halfCap(clock);
        date = Ui.text(Ui.regular, 34, 0xff393939);
        date.setTextAlign(Paint.Align.CENTER);
        date.setLetterSpacing(-.012f);
        temperature = Ui.text(Ui.medium, 30, 0xff282828);
        condition = Ui.text(Ui.regular, 29, 0xff535353);
        type.setTextAlign(Paint.Align.CENTER);
        type.setLetterSpacing(-.027f);
        cue = Ui.text(Ui.medium, 23, 0xff353535);
        info = Ui.text(Ui.medium, 22, 0xff151515);
        console = Ui.text(Ui.light, 56, WHITE);
        console.setLetterSpacing(-.035f);
        pen.setStyle(Paint.Style.STROKE);
        pen.setStrokeCap(Paint.Cap.ROUND);
        pen.setStrokeJoin(Paint.Join.ROUND);
    }

    private final RectF logoBox = new RectF();
    private final Paint type = Ui.text(Ui.displaySemibold,32,WHITE);
    private final Paint glyph = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final PorterDuffColorFilter lightInk = new PorterDuffColorFilter(0xffffffff,PorterDuff.Mode.SRC_IN);
    private final PorterDuffColorFilter darkInk = new PorterDuffColorFilter(0xff101010,PorterDuff.Mode.SRC_IN);
    private void direction(Canvas c, String title, float y, boolean up) {
        float width = cue.measureText(title);
        float x = 960 - (width+41)*.5f + 10;
        pen.setStrokeWidth(2.8f);
        pen.setColor(cue.getColor());
        float dy = up ? 5 : -5;
        c.drawLine(x-10,y+dy,x,y-dy,pen);
        c.drawLine(x,y-dy,x+10,y+dy,pen);
        c.drawText(title, x+30, y+Ui.halfCap(cue), cue);
    }

    /** Keep the separator on the screen axis even as the time changes. */
    private void time(Canvas c, String value) {
        if (value.length() != 5 || value.charAt(2) != ':') {
            c.drawText(value,960,CLOCK_BASE,clock);
            return;
        }
        c.drawText(value,0,2,960-pairOffset,CLOCK_BASE,clock);
        c.drawText(value,3,5,960+pairOffset,CLOCK_BASE,clock);
        ink.setColor(0xff353535);
        c.drawCircle(960,clockCenter-31,14,ink);
        c.drawCircle(960,clockCenter+31,14,ink);
    }

    private void layoutWeather(HomeData.Weather wx) {
        lastWeather = wx;
        lastPrefs = Prefs.version;
        weather = Prefs.weather() && !Double.isNaN(wx.temp) ? HomeData.degrees(wx.temp) : "";
        if (weather.isEmpty()) return;
        forecast = HomeData.condition(wx.code,wx.isDay);
        symbol = wx.code < 0 ? null : Symbols.weather(wx.code,wx.isDay);
        weatherIcon = symbol == null ? 0 : Symbols.width(context,symbol,WEATHER_SYMBOL);
        temperatureWidth = temperature.measureText(weather);
        float total = (weatherIcon > 0 ? weatherIcon + 13 : 0) + temperatureWidth;
        if (!forecast.isEmpty()) total += 46 + condition.measureText(forecast);
        weatherStart = 960 - total*.5f;
    }

    private void drawWeather(Canvas c) {
        float x = weatherStart;
        if (weatherIcon > 0) {
            Symbols.draw(context,c,symbol,x+weatherIcon*.5f,WEATHER_Y,WEATHER_SYMBOL,temperature.getColor());
            x += weatherIcon + 13;
        }
        c.drawText(weather,x,WEATHER_Y+Ui.halfCap(temperature),temperature);
        if (forecast.isEmpty()) return;
        x += temperatureWidth + 23;
        pen.setColor(0x43000000);
        pen.setStrokeWidth(1.6f);
        c.drawLine(x,WEATHER_Y-12,x,WEATHER_Y+12,pen);
        c.drawText(forecast,x+23,WEATHER_Y+Ui.halfCap(condition),condition);
    }

    boolean ambient(Canvas c, String time, String dateText, HomeData.Weather wx, String sleep, String playing) {
        c.save();
        c.scale(k,k);
        direction(c,explore,76,true);
        if (lastDate != dateText) {
            lastDate = dateText;
            day = dateText.isEmpty() ? "" : dateText.substring(0,1).toUpperCase(Ui.locale()) + dateText.substring(1);
        }
        if (wx != lastWeather || lastPrefs != Prefs.version) layoutWeather(wx);
        c.drawText(day,960,flip==null ? 256 : 231,date);
        boolean moving = false;
        if (flip==null) time(c,time);
        else moving = flip.draw(c);
        if (!weather.isEmpty()) {
            c.save();
            if (flip!=null) c.translate(0,14);
            drawWeather(c);
            c.restore();
        }
        if (!sleep.isEmpty()) c.drawText(sleep,1820-info.measureText(sleep),84,info);
        if (playing!=null) c.drawText(playing,960-info.measureText(playing)*.5f,616,info);
        c.restore();
        return moving;
    }

    void hint(Canvas c, boolean browsing) {
        c.save();
        c.scale(k,k);
        direction(c,browsing ? home : controls,browsing ? 1020 : 1004,false);
        c.restore();
    }

    void controls(Canvas c, float progress, int tint, int color, String time) {
        c.drawColor(Ui.alpha(tint,progress));
        if (progress <= .4f) return;
        c.save();
        c.scale(k,k);
        console.setColor(Ui.alpha(color,(progress-.4f)/.6f));
        c.drawText(shortcuts,80,145,console);
        c.drawText(time,1840-console.measureText(time),145,console);
        c.restore();
    }

    /** A single gradient shadow follows focus, including during reordering. */
    void halo(Canvas c, RectF cell, float dx, float focus) {
        if (focus > .01f) {
            c.save();
            c.translate(cell.centerX()+dx,cell.centerY()+cell.height()*.26f);
            c.scale(cell.width()*.91f,cell.height()*1.02f);
            ink.setShader(glow);
            ink.setAlpha(Math.round(focus*235));
            c.drawRect(-1,-1,1,1,ink);
            ink.setShader(null);
            c.restore();
        }
    }

    void panel(Canvas c, RectF cell, float radius, float night) {
        ink.setColor(0xbefafafa);
        if (night<.999f) {
            ink.setAlpha(Math.round(190*(1-night)));
            c.drawRoundRect(cell,radius,radius,ink);
        }
        if (night>.001f) {
            ink.setColor(Ui.alpha(0xcb242424,night));
            c.drawRoundRect(cell,radius,radius,ink);
        }
        pen.setColor(night>.5f ? 0x40ffffff : 0x38000000);
        pen.setStrokeWidth(1.5f*k);
        c.drawRoundRect(cell,radius,radius,pen);
    }

    void tile(Canvas c, RectF cell, float focus, float radius) {
        float cx=cell.centerX(), cy=cell.centerY();
        ink.setColor(INK);
        c.drawRoundRect(cell,radius,radius,ink);
        float rx=cell.width()/2, ry=cell.height()/2;
        c.save();
        c.translate(cx,cy);
        c.scale(rx/112,ry/63);
        float rr=radius*112/rx;
        ink.setShader(sheen);
        ink.setAlpha(255);
        c.drawRoundRect(-112,-63,112,63,rr,rr,ink);
        ink.setShader(null);
        if (focus>0) {
            ink.setColor(Ui.alpha(0xfaffffff,focus));
            c.drawRoundRect(-112,-63,112,63,rr,rr,ink);
        }
        pen.setShader(rim);
        pen.setAlpha(255);
        pen.setStrokeWidth(1.8f);
        c.drawRoundRect(-111,-62,111,62,rr-1,rr-1,pen);
        pen.setShader(null);
        if (focus > 0) {
            pen.setStrokeWidth(1.4f);
            pen.setColor(Ui.alpha(0x38000000,focus));
            c.drawRoundRect(-111.3f,-62.3f,111.3f,62.3f,rr,rr,pen);
        }
        c.restore();
    }

    /** One rendering path for every tile, even while an app is installing or has no usable banner. */
    void mark(Canvas c, HomeApps.Item item, RectF box, float focus) {
        boolean bright = focus>.46f;
        Bitmap logo=item.mark;
        if (logo!=null) {
            float lw=logo.getWidth(),lh=logo.getHeight();
            float scale=(float)Math.sqrt(box.width()*box.height()*.085f
                    /(lw*lh*Math.max(.08f,item.logoInk)))*item.logoScale;
            scale=Math.min(scale,Math.min(box.width()*.76f/lw,box.height()*.58f/lh));
            float dx=lw*scale*.5f,dy=lh*scale*.5f;
            logoBox.set(box.centerX()-dx,box.centerY()-dy,box.centerX()+dx,box.centerY()+dy);
            glyph.setColorFilter(bright ? darkInk : lightInk);
            c.drawBitmap(logo,null,logoBox,glyph);
            return;
        }
        String label=item.label!=null && !item.label.isEmpty()?item.label:item.key;
        if (label==null) return;
        type.setColor(bright ? 0xff101010 : WHITE);
        type.setTextSize(box.height()*.267f);
        type.setTextScaleX(1);
        float width=type.measureText(label), max=box.width()*.82f;
        if (width>max) type.setTextSize(type.getTextSize()*Math.max(.58f,max/width));
        if (type.measureText(label)>max) type.setTextScaleX(max/type.measureText(label));
        c.drawText(label,box.centerX(),box.centerY()-(type.ascent()+type.descent())*.5f,type);
    }
}
