package io.freemytv;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.media.tv.TvContentRating;
import android.media.tv.TvContract;
import android.media.tv.TvView;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.KeyEvent;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.Toast;

import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** A silent antenna guide. Only an explicit watch action starts a hardware session. */
public final class AirActivity extends Activity {
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService reader = Executors.newSingleThreadExecutor();
    private SharedPreferences prefs;
    private AirSource source;
    private FrameLayout root;
    private AirPanel panel;
    private TvView player;
    private boolean active, confirming;
    private int generation;
    private long lastStep;
    AirLineup channels;
    final Map<Long, AirLineup.Schedule> programs = new HashMap<>();
    final Map<Long, Bitmap> logos = new HashMap<>();
    String digits = "", problem, notice;
    boolean video, banner, ready;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        Ui.init(this);
        prefs = getSharedPreferences("air", MODE_PRIVATE);
        root = new FrameLayout(this);
        root.setBackgroundColor(0xff000000);
        panel = new AirPanel(this);
        root.addView(panel, -1, -1);
        setContentView(root);
    }

    @Override protected void onResume() {
        super.onResume();
        active = true;
        ready = false;
        String keep = selected() == null ? prefs.getString("last","") : selected().key();
        source = new AirSource(getContentResolver(), HomeApps.tunerInput(this));
        AirSource session = source;
        reader.execute(() -> {
            List<AirLineup.Channel> stations = session.stations();
            ui.post(() -> {
                if (!active || source != session) return;
                channels = new AirLineup(stations,
                        new HashSet<>(prefs.getStringSet("favorites", Collections.emptySet())), keep);
                ready = true;
                panel.invalidate();
                if (stations.isEmpty()) return;
                refresh.run();
                reader.execute(() -> {
                    for (AirLineup.Channel station : stations) {
                        if (session.closed() || Thread.currentThread().isInterrupted()) return;
                        Bitmap logo = session.logo(station.id);
                        if (logo != null) ui.post(() -> {
                            if (active && source == session) {
                                logos.put(station.id, logo);
                                if (selected() == station) panel.invalidate();
                            }
                        });
                    }
                });
            });
        });
    }

    @Override protected void onPause() {
        active = false;
        stopVideo();
        source.close();
        ui.removeCallbacksAndMessages(null);
        logos.clear();
        programs.clear();
        notice = null;
        confirming = false;
        super.onPause();
    }

    @Override protected void onDestroy() {
        reader.shutdownNow();
        super.onDestroy();
    }

    AirLineup.Channel selected() { return channels == null ? null : channels.selected(); }
    boolean playing() { return player != null; }

    private final Runnable refresh = new Runnable() {
        @Override public void run() {
            if (!active || selected() == null) return;
            AirSource session = source;
            List<AirLineup.Channel> stations = playing()
                    ? Collections.singletonList(selected()) : channels.all;
            reader.execute(() -> {
                long now = System.currentTimeMillis();
                Map<Long,AirLineup.Schedule> result = new HashMap<>();
                for (AirLineup.Channel c : stations) {
                    if (session.closed() || Thread.currentThread().isInterrupted()) return;
                    result.put(c.id, session.programs(c.id, now));
                }
                ui.post(() -> {
                    if (!active || session != source) return;
                    programs.putAll(result);
                    panel.invalidate();
                });
            });
            panel.invalidate();
            ui.removeCallbacks(this);
            ui.postDelayed(this, 60050 - System.currentTimeMillis()%60000);
        }
    };

    private final Runnable hide = () -> { banner = false; panel.invalidate(); };
    private final Runnable clearNotice = () -> { notice = null; panel.invalidate(); };
    private final Runnable timeout = () -> failed("O canal não respondeu");
    private final Runnable tune = this::tune;
    private final Runnable enterNumber = () -> {
        String number = digits;
        digits = "";
        if (!channels.jump(number)) tell("Canal " + number + " não encontrado");
        else if (playing()) watch(false);
        panel.invalidate();
    };

    private void tell(String message) {
        notice = message;
        ui.removeCallbacks(clearNotice);
        ui.postDelayed(clearNotice, 2300);
        panel.invalidate();
    }

    private void showInfo() {
        banner = true;
        ui.removeCallbacks(hide);
        if (video) ui.postDelayed(hide, 4200);
        panel.invalidate();
    }

    private void watch(boolean scrolling) {
        if (selected() == null || !active) return;
        if (player == null) {
            player = new TvView(this);
            player.setFocusable(false);
            root.addView(player, 0, new FrameLayout.LayoutParams(-1,-1));
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
        problem = null;
        video = false;
        generation++;
        ui.removeCallbacks(timeout);
        ui.removeCallbacks(tune);
        showInfo();
        ui.postDelayed(tune, scrolling ? 170 : 0);
    }

    private void tune() {
        if (!playing() || !active) return;
        final int version = generation;
        final AirLineup.Channel station = selected();
        player.setCallback(new TvView.TvInputCallback() {
            private boolean valid() { return active && playing() && generation == version; }

            @Override public void onVideoAvailable(String inputId) {
                // A tuner can report the same first frame more than once.
                if (!valid() || video) return;
                ui.removeCallbacks(timeout);
                video = true;
                prefs.edit().putString("last", station.key()).apply();
                showInfo();
                ui.removeCallbacks(refresh);
                ui.postDelayed(refresh, 1800);
            }
            @Override public void onVideoUnavailable(String inputId, int reason) {
                if (!valid()) return;
                if (video) {
                    video = false;
                    showInfo();
                    ui.postDelayed(timeout, 8500);
                }
            }
            @Override public void onContentBlocked(String inputId, TvContentRating rating) {
                if (valid()) failed("Conteúdo protegido");
            }
            @Override public void onConnectionFailed(String inputId) {
                if (valid()) failed("A antena não respondeu");
            }
            @Override public void onDisconnected(String inputId) {
                if (valid()) failed("Sinal interrompido");
            }
        });
        ui.postDelayed(timeout, 8500);
        try {
            player.tune(source.input, TvContract.buildChannelUri(station.id));
        } catch (RuntimeException denied) {
            AppLog.w("air: tune " + denied.getClass().getSimpleName());
            failed("Reprodução indisponível");
        }
    }

    private void stopVideo() {
        generation++;
        ui.removeCallbacks(tune);
        ui.removeCallbacks(timeout);
        ui.removeCallbacks(hide);
        ui.removeCallbacks(enterNumber);
        confirming = false;
        digits = "";
        video = banner = false;
        problem = null;
        if (player == null) return;
        TvView previous = player;
        player = null;
        previous.setCallback(null);
        try { previous.reset(); } catch (RuntimeException ignored) {}
        root.removeView(previous);
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        panel.invalidate();
        if (active) refresh.run();
    }

    private void failed(String reason) {
        stopVideo();
        problem = reason;
        AppLog.w("air: " + reason);
        panel.invalidate();
    }

    private void systemPlayer() {
        stopVideo();
        if (selected() != null) {
            Intent watch = new Intent(Intent.ACTION_VIEW)
                    .setDataAndType(TvContract.buildChannelUri(selected().id), TvContract.Channels.CONTENT_ITEM_TYPE)
                    .setPackage("com.tcl.tv");
            try { startActivity(watch); return; } catch (RuntimeException ignored) {}
        }
        try {
            Intent original = HomeApps.liveTv(this);
            if (original != null) { startActivity(original); return; }
        } catch (RuntimeException ignored) {}
        Toast.makeText(this, "TV da TCL indisponível", Toast.LENGTH_SHORT).show();
    }

    @Override public void onBackPressed() {
        if (!digits.isEmpty()) {
            ui.removeCallbacks(enterNumber);
            digits = "";
        } else if (problem != null) problem = null;
        else if (playing()) stopVideo();
        else { finish(); return; }
        panel.invalidate();
    }

    private void star() {
        boolean removing = channels.favorite(selected());
        channels.toggleStar();
        prefs.edit().putStringSet("favorites", new HashSet<>(channels.stars)).apply();
        tell(removing ? "Removido dos favoritos" : "Adicionado aos favoritos");
    }

    @Override public boolean dispatchKeyEvent(KeyEvent event) {
        int key = event.getKeyCode();
        boolean down = event.getAction() == KeyEvent.ACTION_DOWN;
        boolean first = event.getRepeatCount() == 0;
        if (key == KeyEvent.KEYCODE_BACK) {
            if (down && first) onBackPressed();
            return true;
        }
        if (!active || !ready) return super.dispatchKeyEvent(event);
        if (key == KeyEvent.KEYCODE_DPAD_CENTER || key == KeyEvent.KEYCODE_ENTER
                || key == KeyEvent.KEYCODE_NUMPAD_ENTER) {
            if (down) {
                if (first) confirming = true;
            } else if (confirming) {
                confirming = false;
                if (event.isCanceled() || event.getAction() != KeyEvent.ACTION_UP) return true;
                boolean hold = event.getEventTime()-event.getDownTime() >= 600;
                if (hold || problem != null || selected() == null) systemPlayer();
                else if (!digits.isEmpty()) { ui.removeCallbacks(enterNumber); enterNumber.run(); }
                else if (playing()) stopVideo();
                else watch(false);
            }
            return true;
        }
        if (selected() == null || problem != null) return super.dispatchKeyEvent(event);
        if (key == KeyEvent.KEYCODE_MENU) {
            if (first && down) systemPlayer();
            return true;
        }
        boolean digit = key >= KeyEvent.KEYCODE_0 && key <= KeyEvent.KEYCODE_9;
        if (digit || key == KeyEvent.KEYCODE_PERIOD || key == KeyEvent.KEYCODE_MINUS) {
            if (first && down && digits.length() < 7 && (digit || (!digits.isEmpty() && !digits.contains(".")))) {
                digits += digit ? String.valueOf(key-KeyEvent.KEYCODE_0) : ".";
                ui.removeCallbacks(enterNumber);
                ui.postDelayed(enterNumber, 1450);
                panel.invalidate();
            }
            return true;
        }
        if (key == KeyEvent.KEYCODE_DPAD_UP || key == KeyEvent.KEYCODE_DPAD_DOWN
                || key == KeyEvent.KEYCODE_CHANNEL_UP || key == KeyEvent.KEYCODE_CHANNEL_DOWN) {
            // In a list Up moves toward the first row. During playback Up increases the channel number.
            boolean previous = key == KeyEvent.KEYCODE_CHANNEL_DOWN
                    || key == (playing() ? KeyEvent.KEYCODE_DPAD_DOWN : KeyEvent.KEYCODE_DPAD_UP);
            if (down && (first || event.getEventTime() - lastStep >= 85)) {
                lastStep = event.getEventTime();
                ui.removeCallbacks(enterNumber);
                digits = "";
                if (channels.visible.size() > 1) {
                    channels.move(previous ? -1 : 1);
                    if (playing()) watch(!first);
                    panel.invalidate();
                }
            }
            return true;
        }
        if (key == KeyEvent.KEYCODE_DPAD_LEFT || key == KeyEvent.KEYCODE_DPAD_RIGHT
                || key == KeyEvent.KEYCODE_INFO || key == KeyEvent.KEYCODE_GUIDE) {
            if (!down || !first) return true;
            if (playing()) {
                if (key == KeyEvent.KEYCODE_GUIDE) stopVideo();
                else showInfo();
            } else if (key == KeyEvent.KEYCODE_DPAD_RIGHT) star();
            else if (key == KeyEvent.KEYCODE_DPAD_LEFT) {
                boolean wasFiltered = channels.filtered;
                channels.rebuild(!wasFiltered, selected().key());
                if (!wasFiltered && !channels.filtered) tell("Use a seta para a direita para adicionar um favorito");
                panel.invalidate();
            }
            return true;
        }
        return super.dispatchKeyEvent(event);
    }
}
