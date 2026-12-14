package io.freemytv;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.Window;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.List;
import java.util.function.Consumer;

/** A single, user-initiated voice query. No audio buffers, transcripts or partial results on disk. */
final class MonoVoice {
    private final Activity host;
    private final float scale;
    private final Dialog dialog;
    private final TextView heading, detail;
    private final Meter meter;
    private final LinearLayout actions, suggestions;
    private final Consumer<String> result;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final String prompt;
    private final Runnable timeout = () -> fail("Tempo esgotado", "Não recebi uma resposta do serviço de voz.", -1);
    private SpeechRecognizer active;
    private boolean secondTry, retried;
    private final Runnable begin = this::listen;
    private long startedAt;
    private static final int INK = 0xff18181a, ASH = 0xffe9e9eb;

    MonoVoice(Activity activity, float k, String prompt, Consumer<String> result, Runnable type, Runnable phone) {
        host = activity;
        scale = k;
        this.prompt = prompt;
        this.result = result;
        dialog = new Dialog(host);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.getWindow().setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        dialog.getWindow().setDimAmount(.38f);
        LinearLayout box = new LinearLayout(host);
        box.setBackground(round(0xfffafafa, 44));
        box.setGravity(Gravity.CENTER_HORIZONTAL);
        box.setPadding(px(42), px(34), px(42), px(40));
        box.setOrientation(LinearLayout.VERTICAL);
        meter = new Meter(host);
        box.addView(meter, -1, px(154));
        heading = label(46, INK);
        heading.setTypeface(Ui.displaySemibold);
        heading.setMaxLines(2);
        heading.setEllipsize(android.text.TextUtils.TruncateAt.END);
        heading.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        box.addView(heading, -1, -2);
        detail = label(26, 0xff5e5e64);
        detail.setPadding(0, px(14), 0, px(20));
        box.addView(detail, -1, -2);
        suggestions = new LinearLayout(host);
        suggestions.setOrientation(LinearLayout.VERTICAL);
        box.addView(suggestions, -1, -2);
        actions = new LinearLayout(host);
        actions.setGravity(Gravity.CENTER);
        box.addView(actions, -1, px(80));
        action("Tentar de novo", () -> { secondTry = !secondTry; start(); });
        action("Teclado", () -> { close(); type.run(); });
        if (phone != null) action("Celular", () -> { close(); phone.run(); });
        dialog.setContentView(box);
        dialog.setOnDismissListener(d -> release());
        dialog.setOnKeyListener((d, code, event) -> {
            if (actions.getVisibility() != View.VISIBLE && (code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER)) {
                if (event.getAction() == KeyEvent.ACTION_UP) close();
                return true;
            }
            return false;
        });
    }

    void show() {
        dialog.show();
        dialog.getWindow().setLayout(px(962), -2);
        start();
    }

    boolean showing() { return dialog.isShowing(); }

    void close() {
        release();
        if (showing()) dialog.dismiss();
    }

    private void release() {
        handler.removeCallbacks(timeout);
        handler.removeCallbacks(begin);
        SpeechRecognizer old = active;
        active = null;
        if (old != null) {
            try { old.cancel(); } catch (RuntimeException ignored) {}
            try { old.destroy(); } catch (RuntimeException ignored) {}
        }
        meter.level(0);
    }

    private void start() {
        release();
        startedAt = android.os.SystemClock.elapsedRealtime();
        retried = false;
        suggestions.removeAllViews();
        actions.setVisibility(View.GONE);
        heading.setText("Preparando o microfone…");
        detail.setText("Voltar para cancelar");
        // Let the OK click subside before the service starts looking for speech.
        handler.postDelayed(begin, 160);
        handler.postDelayed(timeout, VoicePolicy.MAX_MS);
    }

    private long elapsed() { return android.os.SystemClock.elapsedRealtime() - startedAt; }

    private void listen() {
        if (!showing()) return;
        try {
            AudioManager audio = (AudioManager) host.getSystemService(Context.AUDIO_SERVICE);
            if (audio != null && audio.isMicrophoneMute()) {
                fail("Microfone desativado", "Verifique o interruptor de microfone e a privacidade da TV.", -2);
                return;
            }
            // Use the installed speech service directly, never its overlaid input activity.
            boolean local = !secondTry && Build.VERSION.SDK_INT >= 31 &&
                    SpeechRecognizer.isOnDeviceRecognitionAvailable(host);
            if (!local && !SpeechRecognizer.isRecognitionAvailable(host)) {
                fail("Voz indisponível", "Não encontrei um serviço de reconhecimento nesta TV.", -3);
                return;
            }
            active = local ? SpeechRecognizer.createOnDeviceSpeechRecognizer(host) :
                    SpeechRecognizer.createSpeechRecognizer(host);
            active.setRecognitionListener(new Listener(active));
            Intent intent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, secondTry || retried ?
                            RecognizerIntent.LANGUAGE_MODEL_FREE_FORM : RecognizerIntent.LANGUAGE_MODEL_WEB_SEARCH)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "pt-BR")
                    .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                    .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3);
            if (secondTry && (Build.VERSION.SDK_INT < 31 || !SpeechRecognizer.isOnDeviceRecognitionAvailable(host)))
                intent.putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true);

            active.startListening(intent);
            AppLog.w("voice: start local=" + local + " retry=" + secondTry + " resumed=" + retried);
        } catch (RuntimeException ex) {
            fail("Microfone indisponível", "Verifique a permissão de microfone do launcher.", -4);
        }
    }

    private final class Listener implements RecognitionListener {
        final SpeechRecognizer owner;
        private String draft = "";
        Listener(SpeechRecognizer service) { owner = service; }
        private boolean alive() { return owner == active && showing(); }
        @Override public void onReadyForSpeech(Bundle params) {
            if (!alive()) return;
            heading.setText(prompt);
            detail.setText(retried ? "Ouvindo novamente   ·   OK para cancelar" : "Ouvindo em português   ·   OK para cancelar");
        }
        @Override public void onBeginningOfSpeech() {
            if (alive()) detail.setText("Ouvindo…");
        }
        @Override public void onRmsChanged(float rms) {
            if (alive()) meter.level(Math.max(0f, Math.min(1f, (rms + 2) / 12)));
        }
        @Override public void onBufferReceived(byte[] bytes) {}
        @Override public void onEvent(int type, Bundle params) {}
        @Override public void onEndOfSpeech() {
            if (alive()) {
                meter.level(0);
                detail.setText("Processando…");
            }
        }
        @Override public void onError(int error) {
            if (!alive()) return;
            switch (error) {
                case SpeechRecognizer.ERROR_NO_MATCH:
                case SpeechRecognizer.ERROR_SPEECH_TIMEOUT:
                    if (!draft.isEmpty()) {
                        confirmWords(java.util.Collections.singletonList(draft));
                    } else if (VoicePolicy.earlyMiss(elapsed(), retried)) {
                        release();
                        retried = true;
                        heading.setText("Mais um instante…");
                        detail.setText("Aguarde aparecer “Ouvindo”   ·   OK para cancelar");
                        handler.postDelayed(timeout, VoicePolicy.MAX_MS - elapsed());
                        handler.postDelayed(begin, 300);
                    } else fail("Não ouvi a frase", "Fale quando aparecer “Ouvindo”. Se preferir, use o teclado.", error);
                    break;
                case SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS:
                    fail("Sem permissão", "Verifique a permissão de microfone nas configurações da TV.", error); break;
                case SpeechRecognizer.ERROR_AUDIO:
                    fail("Sem sinal do microfone", "A TV não disponibilizou a entrada de áudio.", error); break;
                case SpeechRecognizer.ERROR_RECOGNIZER_BUSY:
                    fail("Microfone ocupado", "Aguarde um instante e tente novamente.", error); break;
                case SpeechRecognizer.ERROR_NETWORK:
                case SpeechRecognizer.ERROR_NETWORK_TIMEOUT:
                    fail("Falha de conexão", "O serviço de voz não respondeu pela rede.", error); break;
                case SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED:
                case SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE:
                    fail("Português indisponível", "Tente novamente para alternar o modo de reconhecimento.", error); break;
                default: fail("Não consegui ouvir", "Tente novamente ou use o teclado.", error);
            }
        }
        private List<String> words(Bundle data) {
            return VoicePolicy.suggestions(data == null ? null : data.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION));
        }
        @Override public void onPartialResults(Bundle data) {
            if (!alive()) return;
            List<String> parts = words(data);
            if (!parts.isEmpty()) {
                draft = parts.get(0);
                heading.setText(draft);
            }
        }
        @Override public void onResults(Bundle data) {
            if (!alive()) return;
            List<String> phrases = words(data);
            if (phrases.isEmpty()) { onError(SpeechRecognizer.ERROR_NO_MATCH); return; }
            float[] scores = data.getFloatArray(SpeechRecognizer.CONFIDENCE_SCORES);
            if (VoicePolicy.confirm(scores, phrases.size(), elapsed())) confirmWords(phrases);
            else accept(phrases.get(0));
        }
    }

    private void accept(String words) {
        AppLog.w("voice: result received");
        close();
        result.accept(words);
    }

    private void confirmWords(List<String> phrases) {
        release();
        if (!showing()) return;
        heading.setText(phrases.size() > 1 ? "Qual destas opções?" : "Confirmar busca?");
        detail.setText("Selecione para buscar ou tente de novo.");
        for (String text : phrases) {
            TextView option = label(30, INK);
            option.setSingleLine(true);
            option.setEllipsize(android.text.TextUtils.TruncateAt.END);
            option.setPadding(px(25), 0, px(25), 0);
            option.setFocusable(true);
            option.setText(text);
            option.setBackground(round(ASH, 36));
            option.setOnFocusChangeListener((v, focused) -> {
                option.setBackground(round(focused ? INK : ASH, 36));
                option.setTextColor(focused ? Color.WHITE : INK);
            });
            option.setOnClickListener(v -> accept(text));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, px(72));
            lp.setMargins(px(28), 0, px(28), px(14));
            suggestions.addView(option, lp);
        }
        actions.setVisibility(View.VISIBLE);
        suggestions.getChildAt(0).requestFocus();
        AppLog.w("voice: confirmation");
    }

    private void fail(String title, String hint, int reason) {
        release();
        if (!showing()) return;
        AppLog.w("voice: error=" + reason);
        heading.setText(title);
        detail.setText(hint);
        actions.setVisibility(View.VISIBLE);
        actions.getChildAt(0).requestFocus();
    }

    private int px(float n) { return Math.round(n * scale); }

    private GradientDrawable round(int color, int radius) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(px(radius));
        return d;
    }

    private TextView label(int size, int color) {
        TextView t = new TextView(host);
        t.setTypeface(Ui.regular);
        t.setGravity(Gravity.CENTER);
        t.setTextSize(0, px(size));
        t.setTextColor(color);
        return t;
    }

    private void action(String name, Runnable click) {
        TextView t = label(26, INK);
        t.setText(name);
        t.setFocusable(true);
        t.setTypeface(Ui.semibold);
        t.setBackground(round(ASH, 36));
        t.setOnFocusChangeListener((v, focused) -> {
            t.setBackground(round(focused ? INK : ASH, 36));
            t.setTextColor(focused ? Color.WHITE : INK);
        });
        t.setOnClickListener(v -> click.run());
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(px(261), px(74));
        p.setMargins(px(8), 0, px(8), 0);
        actions.addView(t, p);
    }

    private final class Meter extends View {
        private final Paint ink = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final int[] heights = {12,24,42,26,50,30,19,39,14};
        private float value;
        Meter(Context c) { super(c); ink.setColor(INK); }
        void level(float v) { value = v; postInvalidateOnAnimation(); }
        @Override protected void onDraw(Canvas canvas) {
            float y = getHeight() * .48f;
            for (int i = 0; i < heights.length; i++) {
                float x = getWidth() * .5f + (i - 4) * px(19);
                float r = px(5);
                float h = px(6 + heights[i] * (.16f + .84f * value));
                canvas.drawRoundRect(x - r, y - h, x + r, y + h, r, r, ink);
            }
        }
    }
}
