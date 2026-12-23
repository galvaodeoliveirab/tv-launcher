package io.freemytv;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.view.View;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** Draw only on navigation, program updates and minute changes. Video is a separate hardware surface. */
final class AirPanel extends View {
    private static final int WHITE = Color.WHITE, ROWS = 7;
    private final LauncherPalette colors;
    private final AirActivity a;
    private final Paint p = Ui.text(Ui.medium, 30, Color.BLACK);
    private final Paint logoPaint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
    private final RectF r = new RectF();
    private final Path path = new Path(), clip = new Path();
    private final LinearGradient glass = new LinearGradient(930,170,1790,650,
            0xff141415,0xff38383c,Shader.TileMode.CLAMP);
    private final LinearGradient shade = new LinearGradient(0,640,0,1080,
            0x00000000,0xee000000,Shader.TileMode.CLAMP);
    private final SimpleDateFormat clock = new SimpleDateFormat("HH:mm",Locale.ROOT);

    AirPanel(AirActivity activity) {
        super(activity);
        a = activity;
        colors = LauncherPalette.of(HomeData.get(activity).isNight(System.currentTimeMillis()));
        ColorMatrix m = new ColorMatrix();
        m.setSaturation(0);
        logoPaint.setColorFilter(new ColorMatrixColorFilter(m));
        r.set(AirActivity.LEFT+1,AirActivity.TOP+1,AirActivity.LEFT+AirActivity.WIDTH-1,
                AirActivity.TOP+AirActivity.HEIGHT-1);
        clip.addRoundRect(r,42,42,Path.Direction.CW);
        setFocusable(true);
    }

    private String time(long ms) { return clock.format(new Date(ms)); }

    private void text(Canvas c, String s, float x, float base, float width, float size, Typeface font, int color) {
        if (s == null || s.isEmpty()) return;
        p.setTypeface(font);
        p.setTextSize(size);
        p.setColor(color);
        int n = p.breakText(s,true,width,null);
        if (n < s.length()) {
            n = p.breakText(s,true,width-p.measureText("…"),null);
            s = s.substring(0,n).trim()+"…";
        }
        c.drawText(s,x,base,p);
    }

    private void box(Canvas c, float x, float y, float w, float h, float radius, int color) {
        p.setColor(color);
        c.drawRoundRect(x,y,x+w,y+h,radius,radius,p);
    }

    private void star(Canvas c, float x, float y, int color) {
        p.setColor(color);
        path.reset();
        for (int i=0; i<10; i++) {
            double angle = Math.PI * i/5;
            float radius = i%2 == 0 ? 17 : 8.5f;
            if (i == 0) path.moveTo(x,y-radius);
            else path.lineTo(x+radius*(float)Math.sin(angle),y-radius*(float)Math.cos(angle));
        }
        path.close();
        c.drawPath(path,p);
    }

    private void play(Canvas c, float x, float y, float size, int color) {
        path.reset();
        path.moveTo(x-size*.65f,y-size);
        path.lineTo(x+size,y);
        path.lineTo(x-size*.65f,y+size);
        path.close();
        p.setColor(color);
        c.drawPath(path,p);
    }

    private void heading(Canvas c, long now) {
        text(c,"TV ao vivo",84,115,820,62,Ui.displaySemibold,colors.ink);
        text(c,"Antena digital",1402,107,245,31,Ui.medium,colors.muted);
        p.setColor(0xffa0a0a4);
        c.drawCircle(1648,96,4,p);
        text(c,time(now),1683,111,166,43,Ui.displaySemibold,colors.ink);
    }

    private void stations(Canvas c) {
        AirLineup list = a.channels;
        int total = list.visible.size();
        int first = Math.min(Math.max(0, total-ROWS), Math.max(0, list.index-ROWS/2));
        String heading = list.filtered ? "Favoritos" : "Todos os canais";
        text(c,heading,112,207,480,33,Ui.semibold,colors.ink);
        p.setTextSize(28);
        p.setTypeface(Ui.medium);
        String position = (list.index+1)+" de "+total;
        text(c,position,797-p.measureText(position),205,220,28,Ui.medium,colors.muted);
        for (int i=first; i<Math.min(first+ROWS,total); i++) {
            AirLineup.Channel station = list.visible.get(i);
            AirLineup.Schedule grid = a.programs.get(station.id);
            boolean current = grid != null && grid.current != null;
            boolean focus = i == list.index;
            float y = 282+(i-first)*98;
            if (focus) box(c,84,y-46,742,92,25,colors.ink);
            int primary = focus ? colors.onSelected : colors.ink;
            int secondary = focus ? colors.onSelected : colors.muted;
            text(c,station.number,115,y+13,136,37,Ui.displaySemibold,focus ? colors.onSelected : colors.muted);
            text(c,station.name,265,y+(current ? -3 : 12),481,34,focus ? Ui.displaySemibold : Ui.displayMedium,primary);
            if (current) text(c,grid.current.title,265,y+28,480,24,Ui.regular,secondary);
            if (list.favorite(station)) star(c,779,y,primary);
        }
    }

    private void stationArt(Canvas c, AirLineup.Channel station) {
        c.save();
        c.clipPath(clip);
        p.setColor(WHITE);
        p.setShader(glass);
        c.drawRect(900,150,1840,690,p);
        p.setShader(null);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(1.7f);
        for (int i=0;i<11;i++) {
            p.setColor(Color.argb(53-i*4,245,245,250));
            c.drawCircle(1657,368,127+i*31,p);
        }
        p.setStyle(Paint.Style.FILL);
        p.setColor(WHITE);
        c.drawCircle(1657,368,99,p);
        Bitmap logo = a.logos.get(station.id);
        if (logo != null) {
            float scale = Math.min(151f/logo.getWidth(),122f/logo.getHeight());
            float dx = scale*logo.getWidth()/2, dy = scale*logo.getHeight()/2;
            r.set(1657-dx,368-dy,1657+dx,368+dy);
            c.drawBitmap(logo,null,r,logoPaint);
        } else play(c,1657,368,34,Color.BLACK);
        c.restore();
        text(c,"CANAL",958,261,300,25,Ui.semibold,0xffd2d2d6);
        text(c,station.number,948,407,549,149,Ui.displayBold,WHITE);
        text(c,station.name,958,499,824,51,Ui.displaySemibold,WHITE);
        text(c,a.previewError == null ? "Sintonizando…" : a.previewError,961,598,815,31,Ui.medium,0xffd2d2d6);
    }

    private void schedule(Canvas c, AirLineup.Schedule grid, long now) {
        AirLineup.Show show = grid == null ? null : grid.current;
        AirLineup.Show next = grid == null ? null : grid.next;
        if (show == null && next == null) {
            text(c,"Programação",911,725,880,38,Ui.displaySemibold,colors.ink);
            text(c,grid == null ? "Consultando a grade da antena…" : "Sem horários disponíveis para este canal.",
                    912,782,910,31,Ui.regular,colors.muted);
            return;
        }
        if (show != null) {
            text(c,"Agora     "+time(show.start)+" – "+time(show.end),912,710,900,28,Ui.medium,colors.muted);
            text(c,show.title,910,771,917,46,Ui.displaySemibold,colors.ink);
            box(c,912,804,912,7,4,colors.surface);
            box(c,912,804,912*show.progress(now),7,4,colors.ink);
        }
        if (next != null) {
            int y = show == null ? 717 : 878;
            text(c,"A seguir",912,y,150,28,Ui.medium,colors.muted);
            text(c,time(next.start)+"   "+next.title,1073,y,758,31,Ui.medium,colors.ink);
        } else if (!show.description.isEmpty()) {
            text(c,show.description.replace('\n',' '),912,877,913,29,Ui.regular,colors.muted);
        }
    }

    private void help(Canvas c, String key, String action, int x, int max) {
        int w = key.equals("OK") ? 66 : 54;
        box(c,x,964,w,46,15,colors.surface);
        if (key.equals("OK")) text(c,key,x+13,996,49,26,Ui.semibold,colors.ink);
        else {
            c.save();
            if (key.equals("left")) c.rotate(180,x+27,987);
            Symbols.draw(a,c,"chevron_right",x+27,987,23,colors.ink);
            c.restore();
        }
        text(c,action,x+w+17,997,max,29,Ui.medium,colors.ink);
    }

    private void guide(Canvas c, long now) {
        c.save();
        if (a.ready && a.video && a.selected() != null) c.clipOutPath(clip);
        c.drawColor(colors.background);
        c.restore();
        heading(c,now);
        if (!a.ready || a.selected() == null) {
            text(c,!a.ready ? "Lendo canais da antena…" : "Nenhum canal disponível no guia",
                    86,499,1680,50,Ui.displaySemibold,colors.ink);
            if (a.ready) text(c,"OK para abrir a TV da TCL     ·     Voltar para sair",88,578,1660,33,Ui.medium,colors.muted);
            return;
        }
        stations(c);
        AirLineup.Channel station = a.selected();
        if (!a.video) stationArt(c,station);
        c.save();
        c.translate(0,30);
        schedule(c,a.programs.get(station.id),now);
        c.restore();
        box(c,84,930,1752,2,1,colors.surface);
        help(c,"OK",a.previewError == null ? "Tela cheia" : "Tentar de novo",94,222);
        help(c,"left",a.channels.filtered ? "Todos os canais" : "Favoritos",380,315);
        help(c,"right",a.channels.favorite(station) ? "Remover dos favoritos" : "Favoritar",778,395);
        text(c,"Segure OK para abrir na TCL",1410,997,431,28,Ui.medium,colors.muted);
    }

    private void playback(Canvas c, long now) {
        if (!a.video) c.drawColor(Color.BLACK);
        if (!a.banner) return;
        AirLineup.Channel channel = a.selected();
        AirLineup.Schedule grid = a.programs.get(channel.id);
        AirLineup.Show show = grid == null ? null : grid.current;
        p.setColor(WHITE);
        p.setShader(shade);
        c.drawRect(0,640,1920,1080,p);
        p.setShader(null);
        text(c,channel.number+"   "+channel.name,92,876,1410,56,Ui.displaySemibold,WHITE);
        text(c,time(now),1682,875,170,45,Ui.displaySemibold,WHITE);
        if (a.video && show != null) {
            text(c,time(show.start)+" – "+time(show.end)+"     "+show.title,94,945,1190,34,Ui.medium,WHITE);
            box(c,94,982,1170,6,3,0x55ffffff);
            box(c,94,982,1170*show.progress(now),6,3,WHITE);
        } else text(c,a.video ? "Antena digital" : "Abrindo canal…",94,946,1060,34,Ui.medium,0xffd2d2d6);
        text(c,"OK   Guia de canais",1500,947,343,31,Ui.medium,WHITE);
    }

    @Override protected void onDraw(Canvas c) {
        float k = Math.min(getWidth()/1920f,getHeight()/1080f);
        c.save();
        c.translate((getWidth()-1920*k)/2,(getHeight()-1080*k)/2);
        c.scale(k,k);
        long now = System.currentTimeMillis();
        if (a.playing()) playback(c,now);
        else guide(c,now);
        if (a.problem != null) {
            c.drawColor(0x70000000);
            box(c,416,365,1088,350,38,colors.background);
            text(c,a.problem,482,468,950,51,Ui.displaySemibold,colors.ink);
            text(c,"OK para abrir este canal na TV da TCL",485,560,940,36,Ui.medium,colors.ink);
            text(c,"Voltar para continuar no guia",485,634,940,32,Ui.regular,colors.muted);
        } else if (!a.digits.isEmpty() || a.notice != null) {
            String message = a.digits.isEmpty() ? a.notice : "Canal  "+a.digits;
            p.setTypeface(Ui.medium);
            p.setTextSize(31);
            float w = Math.min(1520,p.measureText(message)+86);
            box(c,960-w/2,60,w,90,45,colors.ink);
            text(c,message,1003-w/2,116,w-80,31,Ui.medium,colors.onSelected);
        }
        c.restore();
    }
}
