package io.freemytv;

import android.app.Activity;
import android.os.Bundle;
import android.view.KeyEvent;

/** Personal: the record player. Back leaves the music playing. */
public final class MusicActivity extends Activity {
    private MusicView view;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        Ui.init(this);
        view = new MusicView(this);
        setContentView(view);
        getWindow().setBackgroundDrawable(null);
    }

    @Override protected void onResume() { super.onResume(); view.resume(); }

    @Override protected void onPause() { view.pause(); super.onPause(); }

    @Override protected void onDestroy() { view.destroy(); super.onDestroy(); }

    @Override public boolean dispatchKeyEvent(KeyEvent e) {
        return view.onKey(e) || super.dispatchKeyEvent(e);
    }
}
