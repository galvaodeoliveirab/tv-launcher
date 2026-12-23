package io.freemytv;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.widget.FrameLayout;
import android.widget.TextView;

/**
 * Personal: a title's trailer, full screen in the app (YouTube's embedded player in a WebView), so Back comes straight
 * back to the card. Its own process (:trailer): the WebView's memory goes when it closes. OK pauses, ◀ ▶ move 10 s.
 * A video that refuses to play embedded opens in the YouTube app instead.
 */
public class TrailerActivity extends Activity {
    public static final class Preview extends TrailerActivity {}

    static void preview(Activity activity, String key) {
        Intent intent = new Intent(activity, Preview.class).putExtra(EXTRA_KEY, key)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_ANIMATION);
        activity.startActivity(intent);
    }

    private final boolean inline = this instanceof Preview;
    private final Runnable timeout = () -> unavailable("Tempo esgotado ao abrir o trailer.");

    private void unavailable(String message) {
        if (leaving || isFinishing()) return;
        hint.setText(message);
        hint.setAlpha(1);
        handler.removeCallbacks(timeout);
        handler.postDelayed(this::leave, 1800);
    }

    static final String EXTRA_KEY = "key", EXTRA_TITLE = "title";

    private final Handler handler = new Handler(Looper.getMainLooper());
    private WebView web;
    private TextView hint;
    private String key;
    private boolean leaving;

    static void open(Context c, String key, String title) {
        Intent i = new Intent(c, TrailerActivity.class).putExtra(EXTRA_KEY, key).putExtra(EXTRA_TITLE, title)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        c.startActivity(i);
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        key = getIntent().getStringExtra(EXTRA_KEY);
        if (key == null || !key.matches("[A-Za-z0-9_-]{6,20}")) {
            finish();
            return;
        }
        FrameLayout root = new FrameLayout(this);
        FrameLayout player = root;
        if (inline) {
            player = new FrameLayout(this);
            FrameLayout panel = player;
            panel.setClipToOutline(true);
            panel.setOutlineProvider(new android.view.ViewOutlineProvider() {
                @Override public void getOutline(View v, android.graphics.Outline outline) {
                    outline.setRoundRect(0, 0, v.getWidth(), v.getHeight(), v.getHeight()*42f/Gallery.VIDEO_HEIGHT);
                }
            });
            root.addView(panel, new FrameLayout.LayoutParams(1, 1));
            root.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob) -> {
                if (r-l == or-ol && b-t == ob-ot) return;
                float scale = (r-l)/1920f;
                FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                        Math.round(Gallery.VIDEO_WIDTH*scale),
                        Math.round(Gallery.VIDEO_HEIGHT*scale));
                lp.leftMargin = Math.round(Gallery.ART_LEFT*scale);
                lp.topMargin = Math.round(Gallery.VIDEO_TOP*scale);
                panel.post(() -> panel.setLayoutParams(lp));
            });
        }
        player.setBackgroundColor(Color.BLACK);
        web = new WebView(this);
        web.setBackgroundColor(Color.BLACK);
        web.setFocusable(false);   // keys come here (dispatchKeyEvent), not to the page
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        web.setWebChromeClient(new WebChromeClient());
        web.addJavascriptInterface(new Bridge(), "Trailer");
        player.addView(web, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        hint = new TextView(this);
        String title = getIntent().getStringExtra(EXTRA_TITLE);
        hint.setText((title == null ? "" : title + "   ·   ") + "OK pausa   ◀ ▶ 10 s   Voltar sai");
        hint.setTextColor(0xE6FFFFFF);
        hint.setTextSize(16);
        hint.setPadding(28, 14, 28, 14);
        hint.setBackgroundColor(0x99000000);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        lp.bottomMargin = 48;
        player.addView(hint, lp);
        if (inline) {
            hint.setText("Carregando trailer…");
            hint.setTextSize(12);
            handler.postDelayed(timeout, 18000);
        } else handler.postDelayed(() -> hint.animate().alpha(0).setDuration(600), 4000);
        setContentView(root);
        root.setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);

        String html = "<!doctype html><html><head><meta name=viewport content='width=device-width,initial-scale=1'>"
                + "<style>html,body,#p{margin:0;padding:0;width:100%;height:100%;background:#000;overflow:hidden}</style></head>"
                + "<body><div id=p></div><script>"
                + "var player;function onYouTubeIframeAPIReady(){player=new YT.Player('p',{width:'100%',height:'100%',"
                + "videoId:'" + key + "',playerVars:{autoplay:1,controls:0,rel:0,fs:0,disablekb:1,iv_load_policy:3,"
                + "playsinline:1,hl:'pt',cc_lang_pref:'pt'},events:{onReady:function(e){e.target.playVideo();},"
                + "onStateChange:function(e){if(e.data===0)Trailer.ended();if(e.data===1)Trailer.started();},onError:function(e){Trailer.failed(e.data);}}});}"
                + "function toggle(){if(!player||!player.getPlayerState)return;"
                + "if(player.getPlayerState()===1)player.pauseVideo();else player.playVideo();}"
                + "function seek(d){if(!player||!player.getCurrentTime)return;player.seekTo(Math.max(0,player.getCurrentTime()+d),true);}"
                + "</script><script src='https://www.youtube.com/iframe_api'></script></body></html>";
        // An https origin of our own: YouTube's embedded player refuses pages without one (error 153).
        web.loadDataWithBaseURL("https://" + getPackageName(), html, "text/html", "utf-8", null);
    }

    private final class Bridge {
        @JavascriptInterface public void started() {
            if (!inline) return;
            handler.post(() -> {
                if (leaving || isFinishing()) return;
                handler.removeCallbacks(timeout);
                hint.setText("OK pausa   ◀ ▶ 10 s   Voltar sai");
                hint.setAlpha(1);
                hint.animate().alpha(0).setStartDelay(1800).setDuration(300);
                AppLog.w("trailer preview playing");
            });
        }

        @JavascriptInterface public void ended() {
            handler.post(TrailerActivity.this::leave);
        }

        @JavascriptInterface public void failed(int code) {
            if (inline) {
                AppLog.w("trailer preview error " + code);
                handler.post(() -> unavailable("Este trailer não permite reprodução aqui."));
                return;
            }
            AppLog.w("trailer: embedded player error " + code + ", opening YouTube");
            handler.post(() -> {
                try {
                    Intent i = new Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://www.youtube.com/watch?v=" + key))
                            .setPackage("com.google.android.youtube.tv").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    startActivity(i);
                } catch (ActivityNotFoundException | SecurityException e) {
                    AppLog.w("trailer: no YouTube app");
                }
                leave();
            });
        }
    }

    @Override public boolean dispatchKeyEvent(KeyEvent e) {
        if (web == null) return super.dispatchKeyEvent(e);
        int code = e.getKeyCode();
        boolean down = e.getAction() == KeyEvent.ACTION_DOWN;
        switch (code) {
            case KeyEvent.KEYCODE_BACK:
                if (!down) leave();
                return true;
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_NUMPAD_ENTER:
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
            case KeyEvent.KEYCODE_MEDIA_PLAY:
            case KeyEvent.KEYCODE_MEDIA_PAUSE:
                if (down && e.getRepeatCount() == 0) web.evaluateJavascript("toggle()", null);
                return true;
            case KeyEvent.KEYCODE_DPAD_LEFT:
            case KeyEvent.KEYCODE_MEDIA_REWIND:
                if (down) web.evaluateJavascript("seek(-10)", null);
                return true;
            case KeyEvent.KEYCODE_DPAD_RIGHT:
            case KeyEvent.KEYCODE_MEDIA_FAST_FORWARD:
                if (down) web.evaluateJavascript("seek(10)", null);
                return true;
            case KeyEvent.KEYCODE_DPAD_UP:
            case KeyEvent.KEYCODE_DPAD_DOWN:
                return true;
            default:
                return super.dispatchKeyEvent(e);   // volume, Home and the rest stay with the TV
        }
    }

    private void leave() {
        if (leaving) return;
        leaving = true;
        finish();
        if (inline) overridePendingTransition(0, 0);
    }

    @Override protected void onPause() {
        super.onPause();
        if (!isFinishing()) leave();   // Home or another app on top: the trailer stops
    }

    @Override protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        if (web != null) {
            if (web.getParent() instanceof ViewGroup) ((ViewGroup) web.getParent()).removeView(web);
            web.loadUrl("about:blank");
            web.destroy();
            web = null;
        }
        super.onDestroy();
        // This process only plays trailers: let it go now rather than keep a WebView's memory on a 2 GB TV.
        handler.postDelayed(() -> android.os.Process.killProcess(android.os.Process.myPid()), 300);
    }
}
