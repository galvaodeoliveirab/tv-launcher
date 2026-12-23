package io.freemytv;

import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Shader;

/** Static, resolution-independent paper folds. The app row moves on a separate layer. */
final class PaperBackdrop {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path[] sheets = new Path[4];
    private final Shader[] light = new Shader[4];

    PaperBackdrop() {
        // Each edge continues outside the screen so there are no visible seams.
        fold(0, 212, 740, 740, 1130, -42, 142, 610, 88, 950, 534, 0xffdadde1);
        fold(1, 312, 840, 834, 1240, 10, 215, 780, 119, 1030, 618, 0xffe1e3e6);
        fold(2, 450, 710, 820, 1190, 244, 295, 1110, 249, 1250, 661, 0xffd6d9df);
        fold(3, 540, 785, 788, 1380, 392, 377, 1240, 361, 1330, 740, 0xffe0e2e6);
    }

    private void fold(int i, float start, float ax, float ay, float bx, float by, float end,
                      float x0, float y0, float x1, float y1, int shade) {
        Path p = sheets[i] = new Path();
        p.moveTo(-1,start);
        p.cubicTo(ax,ay,bx,by,1921,end);
        p.lineTo(1921,1081);
        p.lineTo(-1,1081);
        p.close();
        light[i] = new LinearGradient(x0,y0,x1,y1,
                new int[]{0xffffffff,0xffffffff,shade,Mono.PAPER},
                new float[]{0,.32f,.72f,1},Shader.TileMode.CLAMP);
    }

    void draw(Canvas c, float scale) {
        c.save();
        c.scale(scale,scale);
        for (int i=0; i<sheets.length; i++) {
            paint.setShader(light[i]);
            c.drawPath(sheets[i],paint);
        }
        c.restore();
    }
}
