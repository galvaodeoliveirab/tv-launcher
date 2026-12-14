package io.freemytv;

import android.animation.ValueAnimator;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Shader;
import android.os.SystemClock;

/** Two independent mechanical leaves. Only the changing pair turns, around its horizontal hinge. */
final class FlipClock {
    private static final float W=147, H=111, GAP=12;
    private static final long TURN=430;
    private final Paint face = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint digits = Ui.numbers(Ui.displaySemibold,210,0xfffafafa);
    private final LinearGradient shade = new LinearGradient(0,-H,0,H,
            new int[]{0xff303030,0xff1b1b1b,0xff292929,0xff1c1c1c},
            new float[]{0,.497f,.502f,1}, Shader.TileMode.CLAMP);
    private final Matrix matrix = new Matrix();
    private final float[] source={-W,-H, W,-H, W,H, -W,H}, target=new float[8];
    private final float base;
    private String previous, current;
    private long start;

    FlipClock() {
        digits.setTextAlign(Paint.Align.CENTER);
        digits.setLetterSpacing(-.038f);
        base=Ui.halfCap(digits);
    }

    void setTime(String time, boolean animate) {
        if (time.equals(current)) return;
        previous=current;
        current=time;
        start=animate && previous!=null && ValueAnimator.areAnimatorsEnabled()
                ? SystemClock.uptimeMillis() : 0;
    }

    boolean draw(Canvas c) {
        if (current==null || current.length()!=5) return false;
        float p=start==0 ? 1 : Ui.clamp((SystemClock.uptimeMillis()-start)/(float)TURN);
        pair(c,960-W-GAP,0,p);
        pair(c,960+W+GAP,3,p);
        return p<1;
    }

    private void pair(Canvas c,float cx,int index,float p) {
        c.save();
        c.translate(cx,389);
        face.setColor(0x0c000000);
        for (int i=1;i<=4;i++) c.drawRoundRect(-W-i, -H+4, W+i, H+4+i*2,25+i,25+i,face);
        if (p>=1 || previous==null || previous.regionMatches(index,current,index,2)) {
            plate(c,current,index);
        } else {
            half(c,current,index,true,0);
            half(c,previous,index,false,0);
            float a=(float)Math.PI*p*p*(3-2*p);
            float cos=(float)Math.cos(a), sin=(float)Math.sin(a);
            boolean top=cos>=0;
            if (Math.abs(cos)>.022f) {
                // Perspective changes at the free edge only. The hinge stays fixed.
                float depth=sin*(top ? 1 : -1)*.085f;
                float far=1/(1-depth), near=1/(1+depth), height=Math.abs(cos)*H;
                target[0]=-W*far; target[1]=-height*far; target[2]=W*far; target[3]=target[1];
                target[4]=W*near; target[5]=height*near; target[6]=-W*near; target[7]=target[5];
                matrix.setPolyToPoly(source,0,target,0,4);
                c.save();
                c.concat(matrix);
                half(c,top ? previous : current,index,top,Math.round(108*sin));
                c.restore();
            }
        }
        face.setColor(0xff090909);
        c.drawRect(-W,-1.8f,W,1.8f,face);
        face.setColor(0xff474747);
        c.drawRoundRect(-W+2,-7,-W+6,7,2,2,face);
        c.drawRoundRect(W-6,-7,W-2,7,2,2,face);
        c.restore();
    }

    private void half(Canvas c,String text,int index,boolean top,int shadow) {
        c.save();
        c.clipRect(-W,top ? -H : 0,W,top ? 0 : H);
        plate(c,text,index);
        if (shadow>0) {
            face.setColor(shadow<<24);
            c.drawRoundRect(-W,-H,W,H,25,25,face);
        }
        c.restore();
    }

    private void plate(Canvas c,String text,int index) {
        face.setShader(shade);
        face.setAlpha(255);
        c.drawRoundRect(-W,-H,W,H,25,25,face);
        face.setShader(null);
        c.drawText(text,index,index+2,0,base,digits);
    }
}
