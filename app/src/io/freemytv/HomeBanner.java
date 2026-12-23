package io.freemytv;

import android.graphics.*;
import android.text.TextPaint;
import android.text.TextUtils;
import java.util.Locale;

/** One cached still, with a solid reading area that fades into the photo. */
final class HomeBanner {
    final Backdrop art;
    final String pkg, title, service, detail;
    private final Paint photo = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final TextPaint heading = new TextPaint(Ui.text(Ui.displayBold,70,Color.WHITE));
    private final Paint brand = Ui.text(Ui.semibold,26,Color.WHITE);
    private final Paint meta = Ui.text(Ui.medium,26,Color.WHITE);
    private final RectF frame = new RectF(125,171,1795,694);
    private final RectF image = new RectF();
    private final Path clip = new Path();
    private final String first, second;
    private final Shader day, night;

    HomeBanner(Backdrop art, Recs.Pick movie, String pkg, String name, String offer) {
        this.art = art;
        this.pkg = pkg;
        title = movie.title.trim().replace('\n',' ');
        service = name.toUpperCase(Locale.ROOT);
        String year = movie.year == null ? "" : movie.year;
        String info = offer.isEmpty() ? movie.rating : offer;
        detail = info == null || info.isEmpty() ? year : year.isEmpty() ? info : year+"   ·   "+info;
        brand.setLetterSpacing(.12f);
        heading.setLetterSpacing(-.032f);
        if (heading.measureText(title)>1250) heading.setTextSize(55);
        int end = heading.breakText(title,true,652,null);
        if (end<title.length()) {
            int space = title.lastIndexOf(' ',end);
            if (space>0) end = space;
        }
        first = title.substring(0,end).trim();
        second = TextUtils.ellipsize(title.substring(end).trim(),heading,652,TextUtils.TruncateAt.END).toString();
        clip.addRoundRect(frame,42,42,Path.Direction.CW);
        float width = frame.height()*art.wide.getWidth()/art.wide.getHeight();
        image.set(frame.right-width,frame.top,frame.right,frame.bottom);
        day = shade(0xffeceef1);
        night = shade(0xff15161a);
    }

    private Shader shade(int base) {
        return new LinearGradient(635,0,1100,0,new int[]{base,Ui.alpha(base,.93f),base&0xffffff},
                new float[]{0,.27f,1},Shader.TileMode.CLAMP);
    }

    void draw(Canvas c, float scale, LauncherPalette colors, float opacity) {
        if (opacity<=.001f) return;
        c.save();
        c.scale(scale,scale);
        c.clipPath(clip);
        photo.setAlpha(Math.round(opacity*255));
        c.drawBitmap(art.wide,null,image,photo);
        photo.setShader(colors.dark ? night : day);
        c.drawRect(frame,photo);
        photo.setShader(null);
        heading.setColor(Ui.alpha(colors.ink,opacity));
        brand.setColor(Ui.alpha(colors.text,opacity));
        meta.setColor(Ui.alpha(colors.text,opacity));
        float line = heading.getTextSize()*1.09f;
        float y = frame.centerY()+heading.getTextSize()*.38f-(second.isEmpty()?0:line/2);
        c.drawText(service,198,y-heading.getTextSize()-32,brand);
        c.drawText(first,196,y,heading);
        if (!second.isEmpty()) c.drawText(second,196,y+=line,heading);
        c.drawText(detail,198,y+67,meta);
        c.restore();
    }
}
