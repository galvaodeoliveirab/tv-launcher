package io.freemytv;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.LruCache;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Personal: search for a movie or show (TMDB), typed on the TV's keyboard. Results are posters in a row; the
 * focused one shows its IMDb rating, synopsis and where it is in Brazil (subscription, free, rent or buy), each a button
 * that opens the app, plus its trailer (TrailerActivity).
 */
public final class SearchActivity extends Activity {
    private LauncherPalette colors;
    private static final long TYPE_DELAY = 520, FOCUS_DELAY = 240;
    private final ExecutorService images = Executors.newFixedThreadPool(
            Ui.LEGACY || Runtime.getRuntime().availableProcessors() < 4 ? 2 : 4);
    private long artStart;
    private int artReady, artTarget;
    private static final LruCache<String, Bitmap> POSTERS = new LruCache<String, Bitmap>(12 * 1024 * 1024) {
        @Override protected int sizeOf(String key, Bitmap b) { return b.getByteCount(); }
    };

    private final Handler handler = new Handler(Looper.getMainLooper());
    private Recs recs;
    private float k;
    private EditText field;
    private LinearLayout row, actions;
    private HorizontalScrollView rowScroll;
    private TextView status, title, meta, overview;
    private List<Recs.Pick> results = new ArrayList<>();
    private Recs.Pick shown;
    private final ExecutorService worker = Executors.newFixedThreadPool(2);
    private SearchSpec filters = new SearchSpec();
    private Discovery.Session session;
    private Discovery search;
    private volatile int generation;
    private boolean busy, moveToFirst, more;
    private MonoVoice voice;
    private TypePage typePage;
    private final TextView[] chips = new TextView[8];
    private LinearLayout head, tools;
    private View mic, lastFilter, lastCard;
    private TextView apply;
    private final ResultWindow window = new ResultWindow();
    private volatile int posterGeneration;
    private EditText speechTarget;
    private Runnable speechDone;
    private android.app.Dialog modal;
    private int checked, unknown, errors;
    private final Runnable typed = () -> runSearch(false);

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        Ui.init(this);
        colors = LauncherPalette.of(HomeData.get(this).isNight(System.currentTimeMillis()));
        recs = Recs.get(this);
        session = new Discovery.Session(recs);
        k = Math.min(getResources().getDisplayMetrics().widthPixels / 1920f,
                getResources().getDisplayMetrics().heightPixels / 1080f);
        LinearLayout root = vertical();
        root.setBackgroundColor(colors.background);
        root.setPadding(px(84), px(58), px(84), px(32));
        root.setClipChildren(false);
        root.setClipToPadding(false);

        head = new LinearLayout(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView heading = text(58, colors.ink, true);
        heading.setText("Buscar");
        head.addView(heading, px(258), -2);
        field = entry("Título de filme ou série", () -> runSearch(true));
        head.addView(field, new LinearLayout.LayoutParams(0, px(80), 1));
        mic = micButton();
        mic.setContentDescription("Buscar por voz");
        head.addView(mic);
        head.addView(command("Celular", this::phone), offset(168, 78, 16, 0));
        apply = command("Buscar", () -> runSearch(true));
        head.addView(apply, offset(168, 78, 16, 0));
        root.addView(head, -1, px(86));

        tools = new LinearLayout(this);
        tools.setGravity(Gravity.CENTER_VERTICAL);
        Runnable[] menus = {
                () -> choose("Formato", SearchSpec.TYPES, filters.type, n -> filters.type = n),
                () -> choose("Gênero", SearchSpec.GENRES, filters.genre, n -> filters.genre = n),
                this::dates, this::ratings, () -> people(false), () -> people(true),
                () -> choose("Ordenar resultados carregados", SearchSpec.SORT, filters.order, n -> filters.order = n),
                this::reset
        };
        int[] widths = {136, 205, 216, 165, 270, 284, 200, 135};
        for (int i = 0; i < menus.length; i++) {
            chips[i] = command("", menus[i]);
            chips[i].setTextSize(0, px(25));
            chips[i].setPadding(px(12), 0, px(12), 0);
            LinearLayout.LayoutParams cell = offset(0, 68, i == 0 ? 0 : 14, 0);
            cell.weight = widths[i];
            tools.addView(chips[i], cell);
        }
        root.addView(tools, offset(-1, 74, 0, 27));
        lastFilter = chips[0];
        labels();

        status = text(25, colors.muted, false);
        status.setGravity(Gravity.CENTER_VERTICAL);
        single(status);
        root.addView(status, offset(-1, 62, 0, 16));
        row = new LinearLayout(this);
        rowScroll = rail(root, row, 384, 2);
        title = text(46, colors.ink, true);
        single(title);
        root.addView(title, offset(-1, 62, 0, 6));
        meta = text(26, colors.muted, true);
        single(meta);
        root.addView(meta, offset(-1, 38, 0, 3));
        overview = text(27, colors.text, false);
        overview.setMaxLines(3);
        overview.setEllipsize(TextUtils.TruncateAt.END);
        overview.setLineSpacing(0, 1.08f);
        root.addView(overview, offset(-1, 112, 0, 12));
        actions = new LinearLayout(this);
        rail(root, actions, 103, 8);
        setContentView(root);
        field.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(Editable s) {
                invalidateSearch();
                boolean submit = filters.scored() || s.toString().trim().length() == 1;
                status.setText(submit ? "Selecione Buscar para aplicar os filtros." : "Buscando…");
                if (!submit) handler.postDelayed(typed, TYPE_DELAY);
            }
        });
        field.requestFocus();
        runSearch(false);
        if (getIntent().getBooleanExtra("voice", false)) field.post(this::listen);
    }

    private LinearLayout vertical() {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        return col;
    }

    private LinearLayout.LayoutParams offset(int w, int h, int left, int top) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(w < 0 ? w : px(w), h < 0 ? h : px(h));
        lp.leftMargin = px(left);
        lp.topMargin = px(top);
        return lp;
    }

    private HorizontalScrollView rail(LinearLayout root, LinearLayout list, int height, int top) {
        HorizontalScrollView scroll = new HorizontalScrollView(this);
        scroll.setHorizontalScrollBarEnabled(false);
        scroll.setFocusable(false);
        scroll.setPadding(px(3), 0, px(3), 0);
        scroll.setClipToPadding(false);
        list.setGravity(Gravity.CENTER_VERTICAL);
        list.setClipChildren(false);
        list.setPadding(px(17),0,px(17),0);
        scroll.addView(list, new FrameLayout.LayoutParams(-2, -1));
        LinearLayout.LayoutParams lp = offset(-1, height, -20, top);
        lp.rightMargin = -px(20);
        root.addView(scroll, lp);
        return scroll;
    }

    private void single(TextView t) {
        t.setSingleLine(true);
        t.setEllipsize(TextUtils.TruncateAt.END);
    }

    private EditText entry(String hint, Runnable submit) {
        EditText t = new EditText(this);
        t.setSingleLine(true);
        t.setHint(hint);
        t.setHintTextColor(colors.muted);
        t.setTextColor(colors.ink);
        t.setTypeface(Ui.regular);
        t.setTextSize(0, px(30));
        t.setImeOptions(EditorInfo.IME_ACTION_SEARCH | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        t.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        t.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(120)});
        t.setPadding(px(32), 0, px(32), 0);
        t.setBackground(pill(colors.surface, px(40), 0));
        t.setShowSoftInputOnFocus(false);
        t.setOnFocusChangeListener((v, has) -> v.setBackground(pill(has ? colors.background : colors.surface, px(40), has ? colors.ink : 0)));
        t.setOnClickListener(v -> {
            if (phoneKeyboard()) inputPad(t, submit);
            else keyboard(t, true);
        });
        t.setOnEditorActionListener((v, action, e) -> {
            if (action == EditorInfo.IME_ACTION_SEARCH || action == EditorInfo.IME_ACTION_DONE
                    || (e != null && e.getKeyCode() == KeyEvent.KEYCODE_ENTER && e.getAction() == KeyEvent.ACTION_DOWN)) {
                keyboard(t, false);
                submit.run();
                return true;
            }
            return false;
        });
        return t;
    }

    // The Google TV remote IME may display only a "type on your phone" banner.
    // Leave the system's choice intact and offer a self-contained D-pad keyboard in that case.
    private android.app.Dialog pad;
    private boolean phoneKeyboard() {
        try {
            String ime = android.provider.Settings.Secure.getString(getContentResolver(),
                    android.provider.Settings.Secure.DEFAULT_INPUT_METHOD);
            return ime != null && ime.endsWith("ImeBridgeService");
        } catch (SecurityException ignored) { return false; }
    }

    private void inputPad(EditText target, Runnable submit) {
        if (pad != null) return;
        boolean date = (target.getInputType() & android.text.InputType.TYPE_MASK_CLASS)
                == android.text.InputType.TYPE_CLASS_DATETIME;
        android.app.Dialog dialog = new android.app.Dialog(this);
        pad = dialog;
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
        dialog.getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
        dialog.getWindow().setDimAmount(.45f);
        LinearLayout box = vertical();
        box.setPadding(px(40), px(34), px(40), px(40));
        box.setBackground(pill(colors.background, px(38), 0));
        TextView caption = text(25, colors.muted, true);
        caption.setText(date ? target.getHint() + "   ·   Ano, mês/ano ou dia/mês/ano" : target.getHint());
        box.addView(caption, offset(-1, 44, 0, 0));
        TextView display = text(39, colors.ink, true);
        single(display);
        display.setEllipsize(TextUtils.TruncateAt.START);
        display.setGravity(Gravity.CENTER_VERTICAL);
        display.setHint(date ? "2020" : "Digite com as setas e OK");
        display.setHintTextColor(colors.muted);
        display.setText(target.getText().toString());
        box.addView(display, offset(-1, 76, 0, 0));

        Runnable erase = () -> {
            String value = display.getText().toString();
            if (!value.isEmpty()) display.setText(value.substring(0, value.offsetByCodePoints(value.length(), -1)));
        };
        Runnable confirm = () -> {
            dialog.dismiss();
            target.setText(display.getText().toString().trim());
            target.setSelection(target.length());
            if (date) {
                View after = target.focusSearch(View.FOCUS_RIGHT);
                if (after instanceof EditText) after.requestFocus();
                else {
                    View below = target.focusSearch(View.FOCUS_DOWN);
                    if (below != null) below.requestFocus();
                }
            } else if (!target.getText().toString().trim().isEmpty() || target == field) submit.run();
        };
        String[] letters = date ? new String[]{"1234","5678","90/⌫"} :
                new String[]{"ABCDEFGHIJ","KLMNOPQRST","UVWXYZ-.'⌫","1234567890"};
        for (String group : letters) {
            LinearLayout line = new LinearLayout(this);
            for (int i = 0; i < group.length(); i++) {
                String key = group.substring(i, i + 1);
                Runnable press = () -> {
                    if (display.length() < (date ? 10 : 120)) display.append(key);
                };
                TextView tile = command(key, key.equals("⌫") ? erase : press);
                tile.setTextSize(0, px(31));
                if (key.equals("⌫")) tile.setContentDescription("Apagar caractere");
                LinearLayout.LayoutParams cell = offset(0, 76, i == 0 ? 0 : 10, 0);
                cell.weight = 1;
                line.addView(tile, cell);
            }
            box.addView(line, offset(-1, 76, 0, 11));
        }
        LinearLayout controls = new LinearLayout(this);
        controls.addView(command("Limpar", () -> display.setText("")), offset(date ? 165 : 214, 80, 0, 0));
        if (!date) controls.addView(command("Espaço", () -> {
            if (display.length() < 120) display.append(" ");
        }), offset(414, 80, 12, 0));
        LinearLayout.LayoutParams confirmSize = offset(0, 80, 12, 0);
        confirmSize.weight = 1;
        TextView go = command(date ? "Concluir" : "Buscar", confirm);
        go.setActivated(true);
        style(go, false);
        controls.addView(go, confirmSize);
        box.addView(controls, offset(-1, 80, 0, 20));
        dialog.setOnDismissListener(d -> pad = null);
        dialog.setOnKeyListener((d, code, e) -> {
            if (code == KeyEvent.KEYCODE_DEL) {
                if (e.getAction() == KeyEvent.ACTION_DOWN) erase.run();
                return true;
            }
            if (!date && voiceKey(code)) {
                if (e.getAction() == KeyEvent.ACTION_UP && !e.isCanceled()) {
                    dialog.dismiss();
                    speak(target, submit);
                }
                return true;
            }
            if (code == KeyEvent.KEYCODE_ENTER && e.getDeviceId() < 0) {
                if (e.getAction() == KeyEvent.ACTION_DOWN) confirm.run();
                return true;
            }
            int c = e.getUnicodeChar();
            if (c <= 0 || Character.isISOControl(c) || (date && !Character.isDigit(c) && c != '/')) return false;
            if (e.getAction() == KeyEvent.ACTION_DOWN && display.length() < (date ? 10 : 120))
                display.append(new String(Character.toChars(c)));
            return true;
        });
        dialog.setContentView(box);
        dialog.show();
        dialog.getWindow().setLayout(px(date ? 670 : 1140), -2);
    }

    private void keyboard(EditText target, boolean show) {
        InputMethodManager manager = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
        if (manager == null) return;
        if (show) {
            target.requestFocus();
            manager.showSoftInput(target, InputMethodManager.SHOW_IMPLICIT);
        } else manager.hideSoftInputFromWindow(target.getWindowToken(), 0);
    }

    private TextView command(String label, Runnable run) {
        TextView b = text(27, colors.ink, true);
        single(b);
        b.setGravity(Gravity.CENTER);
        b.setText(label);
        b.setFocusable(true);
        b.setBackground(pill(colors.surface, px(40), 0));
        b.setOnFocusChangeListener((v, has) -> style(b, has));
        b.setOnClickListener(v -> run.run());
        return b;
    }

    private void style(TextView v, boolean has) {
        v.setBackground(pill(has ? colors.ink : v.isActivated() ? colors.background : colors.surface, px(40),
                has || !v.isActivated() ? 0 : 0xff929296));
        v.setTextColor(has ? colors.onSelected : colors.ink);
    }

    private void labels() {
        String[] names = {filters.type == 0 ? "Formato" : SearchSpec.TYPES[filters.type],
                filters.genre == 0 ? "Gênero" : SearchSpec.GENRES[filters.genre], filters.period(),
                filters.minimum == 0 ? "IMDb" : "IMDb " + SearchSpec.rating(filters.minimum),
                filters.actor == 0 ? "Elenco" : filters.actorName,
                filters.director == 0 ? "Direção" : filters.directorName,
                filters.order == 0 ? "Ordenar" : SearchSpec.SORT[filters.order], "Limpar"};
        boolean[] on = {filters.type != 0, filters.genre != 0, !filters.from.isEmpty() || !filters.until.isEmpty(),
                filters.minimum != 0, filters.actor != 0, filters.director != 0, filters.order != 0, false};
        for (int i = 0; i < names.length; i++) {
            TextView chip = chips[i];
            chip.setText(names[i]);
            chip.setContentDescription((i == 4 && on[i] ? "Elenco, " : i == 5 && on[i] ? "Direção, " : "") + names[i]);
            chip.setAutoSizeTextTypeUniformWithConfiguration(Math.max(1, px(19)), Math.max(2, px(25)), 1,
                    android.util.TypedValue.COMPLEX_UNIT_PX);
            chips[i].setActivated(on[i]);
            style(chips[i], chips[i].hasFocus());
        }
    }

    // Voice stays inside Mono. Only an explicit user action requests microphone access.

    private static final int VOICE = 7;

    private View micButton() {
        FrameLayout b = new FrameLayout(this);
        b.setFocusable(true);
        b.setBackground(pill(colors.surface, px(40), 0));
        ImageView icon = new ImageView(this);
        Bitmap mic = Symbols.get(this, "mic");
        if (mic != null) icon.setImageBitmap(mic);
        icon.setColorFilter(colors.ink);
        icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
        b.addView(icon, new FrameLayout.LayoutParams(px(30), px(40), Gravity.CENTER));
        b.setOnFocusChangeListener((v, has) -> {
            v.setBackground(pill(has ? colors.ink : colors.surface, px(40), 0));
            icon.setColorFilter(has ? colors.onSelected : colors.ink);
            v.animate().scaleX(has ? 1.08f : 1f).scaleY(has ? 1.08f : 1f).setDuration(140);
        });
        b.setOnClickListener(v -> listen());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(px(80), px(80));
        lp.leftMargin = px(20);
        b.setLayoutParams(lp);
        return b;
    }

    private void listen() {
        speak(field, () -> runSearch(true));
    }

    private void speak(EditText target, Runnable done) {
        if (speechTarget != null || (voice != null && voice.showing())) return;
        moveToFirst = false;
        keyboard(target, false);
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            speechTarget = target;
            speechDone = done;
            requestPermissions(new String[]{android.Manifest.permission.RECORD_AUDIO}, VOICE);
        } else startVoice(target, done);
    }

    private void startVoice(EditText target, Runnable done) {
        if (isFinishing() || isDestroyed() || !target.isAttachedToWindow() || !resumed) return;
        voice = new MonoVoice(this, k, target == field ? "Diga o título" : "Diga o nome da pessoa", words -> {
            if (!target.isAttachedToWindow() || isFinishing()) return;
            target.setText(words);
            target.setSelection(target.length());
            done.run();
        }, () -> inputPad(target, done), target == field ? this::phone : null);
        voice.show();
    }

    private void message(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }

    @Override public void onRequestPermissionsResult(int code, String[] permissions, int[] grants) {
        super.onRequestPermissionsResult(code, permissions, grants);
        if (code != VOICE) return;
        EditText target = speechTarget;
        Runnable done = speechDone;
        speechTarget = null;
        speechDone = null;
        if (target != null && grants.length > 0 && grants[0] == android.content.pm.PackageManager.PERMISSION_GRANTED)
            handler.post(() -> startVoice(target, done));
        else {
            message("Microfone sem permissão. Use o teclado ou a opção Celular.");
            if (target == field && search == null) runSearch(false);
        }
    }

    private boolean resumed;

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
    }

    @Override protected void onPause() {
        linkRequest++;
        resumed = false;
        if (voice != null) voice.close();
        voice = null;
        super.onPause();
    }

    private void phone() {
        LinearLayout box = sheet("Buscar pelo celular", 660);
        View panel = phonePanel();
        if (panel == null) {
            modal = null;
            closePhone();
            message("Conecte a TV e o celular à mesma rede.");
            return;
        }
        box.addView(panel, offset(-1, -2, 0, 12));
        box.addView(command("Fechar", () -> modal.dismiss()), offset(-1, 68, 0, 20));
        present(box);
    }

    private View phonePanel() {
        java.net.InetAddress lan = KeyPage.lanAddress(this);
        if (lan == null) return null;
        try {
            android.app.Dialog owner = modal;
            typePage = new TypePage(lan, text -> handler.post(() -> {
                if (isFinishing() || isDestroyed() || typePage == null || owner != modal) return;
                modal.dismiss();
                field.setText(text);
                field.setSelection(field.length());
                runSearch(true);
            }));
        } catch (java.io.IOException | RuntimeException e) {
            AppLog.w("type page: " + e.getClass().getSimpleName());
            return null;
        }
        boolean[][] m = Qr.encode(typePage.url);
        int quiet = 4, n = m.length + 2 * quiet, size = px(370), cell = Math.max(1, size / n);
        Bitmap qr = Bitmap.createBitmap(n * cell, n * cell, Bitmap.Config.ARGB_8888);
        qr.eraseColor(Color.WHITE);
        android.graphics.Canvas c = new android.graphics.Canvas(qr);
        android.graphics.Paint black = new android.graphics.Paint();
        black.setColor(Color.BLACK);
        for (int y = 0; y < m.length; y++) {
            for (int x = 0; x < m.length; x++) {
                if (m[y][x]) c.drawRect((x + quiet) * cell, (y + quiet) * cell, (x + quiet + 1) * cell, (y + quiet + 1) * cell, black);
            }
        }
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setGravity(Gravity.CENTER_HORIZONTAL);
        panel.setPadding(px(20), px(20), px(20), px(18));
        panel.setBackground(pill(colors.surface, px(24), 0));
        panel.setElevation(px(8));
        ImageView image = new ImageView(this);
        image.setImageBitmap(qr);
        panel.addView(image, new LinearLayout.LayoutParams(n * cell, n * cell));
        TextView caption = text(22, colors.muted, false);
        caption.setText("Aponte a câmera para o código");
        caption.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams cl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cl.topMargin = px(10);
        panel.addView(caption, cl);
        return panel;
    }

    // One dialog at a time. Keep focus and all filter state in the underlying activity.
    private LinearLayout sheet(String label, int width) {
        keyboard(field, false);
        modal = new android.app.Dialog(this);
        modal.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
        modal.getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
        modal.getWindow().setDimAmount(.39f);
        modal.getWindow().setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
                | android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN);
        LinearLayout box = vertical();
        box.setPadding(px(42), px(36), px(42), px(36));
        box.setBackground(pill(colors.background, px(36), 0));
        box.setTag(width);
        TextView name = text(39, colors.ink, true);
        name.setText(label);
        box.addView(name, offset(-1, 62, 0, 0));
        modal.setOnDismissListener(d -> {
            if (modal != d) return;
            modal = null;
            closePhone();
        });
        return box;
    }

    private void present(LinearLayout box) {
        modal.setContentView(box);
        modal.show();
        modal.getWindow().setLayout(px((int)box.getTag()), -2);
    }

    private void closePhone() {
        if (typePage != null) typePage.close();
        typePage = null;
    }

    private void accepted() {
        modal.dismiss();
        labels();
        invalidateSearch();
        runSearch(false);
    }

    private LinearLayout scrollList(LinearLayout box, int height) {
        android.widget.ScrollView scroll = new android.widget.ScrollView(this);
        scroll.setFocusable(false);
        LinearLayout list = vertical();
        scroll.addView(list);
        box.addView(scroll, offset(-1, height, 0, 12));
        return list;
    }

    private void choose(String title, String[] items, int current, java.util.function.IntConsumer set) {
        LinearLayout box = sheet(title, 790);
        if (title.startsWith("IMDb")) {
            TextView info = text(22, colors.muted, false);
            info.setText("Somente notas IMDb verificadas, em lotes de 20 títulos.\nInformation courtesy of IMDb (https://www.imdb.com). Used with permission.");
            box.addView(info);
        }
        LinearLayout list = scrollList(box, Math.min(566, items.length * 78 + 4));
        for (int i = 0; i < items.length; i++) {
            int index = i;
            TextView option = command((i == current ? "✓   " : "") + items[i], () -> {
                set.accept(index);
                accepted();
            });
            list.addView(option, offset(-1, 68, 0, 9));
        }
        present(box);
        list.getChildAt(current).requestFocus();
    }

    private void ratings() {
        String[] items = new String[SearchSpec.MIN.length];
        int selected = 0;
        for (int i = 0; i < items.length; i++) {
            items[i] = SearchSpec.rating(SearchSpec.MIN[i]);
            if (SearchSpec.MIN[i] == filters.minimum) selected = i;
        }
        choose("IMDb mínimo", items, selected, i -> filters.minimum = SearchSpec.MIN[i]);
    }

    private void dates() {
        LinearLayout box = sheet("Data de estreia", 860);
        TextView help = text(24, colors.muted, false);
        help.setText("Use ano, mês/ano ou dia/mês/ano. Deixe um lado vazio para buscar sem limite nessa direção.");
        box.addView(help);
        LinearLayout pair = new LinearLayout(this);
        EditText[] input = new EditText[2];
        Runnable save = () -> {
            try {
                String start = SearchSpec.endpoint(input[0].getText().toString(), false);
                String end = SearchSpec.endpoint(input[1].getText().toString(), true);
                if (!end.isEmpty() && start.compareTo(end) > 0) throw new IllegalArgumentException();
                filters.from = start;
                filters.until = end;
                accepted();
            } catch (java.time.DateTimeException | IllegalArgumentException ex) {
                help.setText("Confira a ordem e as datas. Use 2020, 04/2020 ou 25/04/2020.");
            }
        };
        input[0] = entry("De", () -> input[1].requestFocus());
        input[1] = entry("Até", save);
        input[0].setText(SearchSpec.display(filters.from));
        input[1].setText(SearchSpec.display(filters.until));
        for (EditText edit : input) {
            edit.setSelectAllOnFocus(true);
            edit.setInputType(android.text.InputType.TYPE_CLASS_DATETIME | android.text.InputType.TYPE_DATETIME_VARIATION_DATE);
            LinearLayout.LayoutParams lp = offset(0, 74, edit == input[0] ? 0 : 14, 0);
            lp.weight = 1;
            pair.addView(edit, lp);
        }
        box.addView(pair, offset(-1, 76, 0, 24));
        box.addView(command("Aplicar período", save), offset(-1, 68, 0, 18));
        int year = java.time.LocalDate.now().getYear();
        for (int y : new int[]{year, year - 1, 2020, 2010, 2000, 1990, 0}) {
            int last = y == year || y == year - 1 ? y : y + 9;
            String label = y == 0 ? "Qualquer data" : y == last ? "" + y : y + " – " + last;
            box.addView(command(label, () -> {
                filters.from = y == 0 ? "" : y + "-01-01";
                filters.until = y == 0 ? "" : last + "-12-31";
                accepted();
            }), offset(-1, 61, 0, 10));
        }
        present(box);
    }

    private void people(boolean directing) {
        LinearLayout box = sheet(directing ? "Direção" : "Elenco", 1000);
        android.app.Dialog owner = modal;
        TextView hint = text(24, colors.muted, false);
        hint.setText(directing ? "Quem dirigiu o filme ou a série?" : "Qual ator ou atriz participa?");
        box.addView(hint);
        LinearLayout line = new LinearLayout(this);
        Runnable[] submit = new Runnable[1];
        EditText name = entry(directing ? "Nome do diretor ou diretora" : "Nome do ator ou atriz", () -> submit[0].run());
        name.setText(directing ? filters.directorName : filters.actorName);
        name.setSelectAllOnFocus(true);
        line.addView(name, new LinearLayout.LayoutParams(0, -1, 1));
        line.addView(command("Voz", () -> speak(name, submit[0])), offset(112, 74, 12, 0));
        line.addView(command("Pesquisar", () -> submit[0].run()), offset(178, 74, 12, 0));
        box.addView(line, offset(-1, 74, 0, 22));
        box.addView(command(directing ? "Qualquer direção" : "Qualquer elenco", () -> {
            if (directing) { filters.director = 0; filters.directorName = ""; }
            else { filters.actor = 0; filters.actorName = ""; }
            accepted();
        }), offset(-1, 64, 0, 14));
        LinearLayout matches = scrollList(box, 354);
        int[] request = {0};
        submit[0] = () -> {
            keyboard(name, false);
            String q = name.getText().toString().trim();
            if (q.isEmpty()) { hint.setText("Digite ou fale o nome da pessoa."); return; }
            int serial = ++request[0];
            matches.removeAllViews();
            hint.setText("Procurando pessoas…");
            worker.execute(() -> {
                List<Discovery.Person> found;
                try { found = Discovery.people(session, q); }
                catch (Exception e) { found = null; }
                List<Discovery.Person> choices = found;
                handler.post(() -> {
                    if (owner != modal || !owner.isShowing() || serial != request[0] || isDestroyed()) return;
                    if (!q.equals(name.getText().toString().trim())) { hint.setText("Selecione Pesquisar."); return; }
                    if (choices == null) { hint.setText("Sem conexão com o catálogo. Tente novamente."); return; }
                    hint.setText(choices.isEmpty() ? "Nenhuma pessoa encontrada." : "Selecione a pessoa para filtrar.");
                    for (Discovery.Person person : choices) {
                        TextView item = command(person.name + (person.known.isEmpty() ? "" : "   ·   " + person.known), () -> {
                            if (directing) { filters.director = person.id; filters.directorName = person.name; }
                            else { filters.actor = person.id; filters.actorName = person.name; }
                            accepted();
                        });
                        item.setGravity(Gravity.CENTER_VERTICAL);
                        item.setPadding(px(22), 0, px(22), 0);
                        matches.addView(item, offset(-1, 72, 0, 10));
                    }
                    if (matches.getChildCount() > 0) matches.getChildAt(0).requestFocus();
                });
            });
        };
        owner.setOnKeyListener((d, code, e) -> {
            if (!voiceKey(code)) return false;
            if (e.getAction() == KeyEvent.ACTION_UP && !e.isCanceled()) speak(name, submit[0]);
            return true;
        });
        present(box);
    }

    private void reset() {
        filters = new SearchSpec();
        field.setText("");
        labels();
        field.requestFocus();
        runSearch(false);
    }

    private void invalidateSearch() {
        generation++;
        handler.removeCallbacks(typed);
        handler.removeCallbacks(focusDetails);
        focused = null;
        search = null;
        moveToFirst = busy = more = false;
        checked = unknown = errors = 0;
        posterGeneration++;
        window.select(0, 0);
        lastCard = null;
        results.clear();
        row.removeAllViews();
        rowScroll.scrollTo(0, 0);
        clearDetails();
    }

    private void runSearch(boolean moveFocus) {
        handler.removeCallbacks(typed);
        keyboard(field, false);
        if (search != null) {
            if (busy) moveToFirst = moveFocus;
            else if (moveFocus && results.isEmpty() && more) {
                moveToFirst = true;
                more();
            } else if (moveFocus) focusResults();
            return;
        }
        filters.text = field.getText().toString().trim();
        if (!filters.acceptsType(false) && !filters.acceptsType(true)) {
            status.setText("O TMDB não usa esse gênero nesse formato. Troque o gênero ou selecione Todos.");
            return;
        }
        search = new Discovery(session, filters);
        moveToFirst = moveFocus;
        more = true;
        more();
    }

    private void more() {
        if (busy || !more || search == null) return;
        busy = true;
        int version = generation;
        Discovery cursor = search;
        View edge = row.hasFocus() ? lastCard : null;
        status.setText(filters.scored() ? "Verificando as notas do IMDb…" : "Buscando no catálogo…");
        worker.execute(() -> {
            try {
                Discovery.Page batch = cursor.nextMatches(() -> version == generation);
                handler.post(() -> {
                    if (version != generation || isDestroyed()) return;
                    busy = false;
                    int before = results.size();
                    checked += batch.checked;
                    unknown += batch.unknown;
                    errors += batch.errors;
                    // New results follow the cards already seen, even if a later page has higher ratings.
                    cursor.sort(batch.results, filters.order);
                    results.addAll(batch.results);
                    more = batch.more;
                    if (!batch.results.isEmpty()) {
                        boolean advance = edge != null && edge.hasFocus() && edge == lastCard;
                        int position = before == 0 ? 0 : advance ? before : results.indexOf(shown);
                        renderAt(position, row.hasFocus());
                        if (before > 0) AppLog.w("search page: added=" + batch.results.size()
                                + " position=" + (position + 1) + " advanced=" + advance);
                    }
                    String count = results.isEmpty() ? "Nenhum resultado" :
                            results.size() + (results.size() == 1 ? " título" : " títulos");
                    if (filters.scored()) count += "   ·   " + checked + (checked == 1 ? " verificado" : " verificados") +
                            (unknown == 0 ? "" : "   ·   " + unknown +
                                    (filters.minimum == 0 ? " sem nota IMDb no fim" : " sem nota confirmada")) +
                            (batch.indexed ? "" : "   ·   apenas cache disponível") +
                            (errors > 0 ? "   ·   falha de conexão em " + errors : "");
                    if (results.isEmpty()) count += more ? "   ·   Selecione Buscar para continuar." : "   ·   Tente outros filtros.";
                    else if (batch.results.isEmpty()) count += "   ·   Sem novos resultados neste lote" + (more ? ". Pressione → para continuar." : "");
                    status.setText((filters.weekly() ? "Em alta nesta semana   ·   " : "") + count);
                    if (moveToFirst && modal == null && pad == null && (voice == null || !voice.showing())) focusResults();
                    moveToFirst = false;
                });
            } catch (Exception e) {
                AppLog.w("search: " + e.getClass().getSimpleName());
                handler.post(() -> {
                    if (version != generation) return;
                    busy = false;
                    if (results.isEmpty()) {
                        search = null;
                        more = false;
                    }
                    status.setText(recs.throttled() ? "O TMDB pediu uma pausa. Aguarde e tente novamente." :
                            (search == null ? "Falha ao carregar o catálogo. Selecione Buscar para tentar novamente." :
                                    "Falha ao carregar os próximos títulos. Pressione → no último para tentar novamente."));
                });
            }
        });
    }

    private void focusResults() {
        if (lastCard != null && lastCard.getParent() == row) lastCard.requestFocus();
        else if (row.getChildCount() > 0) row.getChildAt(0).requestFocus();
        else if (more && !busy) apply.requestFocus();
    }

    private void preview(Recs.Pick p) {
        handler.removeCallbacks(focusDetails);
        focused = p;
        show(p);
        handler.postDelayed(focusDetails, FOCUS_DELAY);
    }

    // Keep only visible posters and a short prefetch window bound to the cards.
    private int firstBound, lastBound;
    private void bindNearby(int index) {
        int start = Math.max(0, index - 9), end = Math.min(row.getChildCount(), index + 11);
        for (int i = firstBound; i < lastBound; i++) if (i < start || i >= end) {
            FrameLayout card = (FrameLayout)row.getChildAt(i);
            ImageView art = (ImageView)card.getChildAt(0);
            art.setTag(null);
            art.setImageDrawable(null);
            card.getChildAt(1).setVisibility(View.VISIBLE);
        }
        for (int i = start; i < end; i++) if (i < firstBound || i >= lastBound) {
            FrameLayout card = (FrameLayout)row.getChildAt(i);
            ImageView art = (ImageView)card.getChildAt(0);
            String url = Recs.searchPoster(results.get(window.start + i));
            if (url != null) {
                art.setTag(url);
                loadPoster(url, art, (TextView)card.getChildAt(1), i);
            }
        }
        firstBound = start;
        lastBound = end;
    }

    private void renderAt(int position, boolean focus) {
        boolean advancing = window.end > 0 && position >= window.end;
        int local = window.select(position, results.size());
        posterGeneration++;
        firstBound = lastBound = 0;
        artStart = android.os.SystemClock.elapsedRealtime();
        artReady = artTarget = 0;
        for (int i = 0; i < Math.min(8, window.end - window.start); i++)
            if (Recs.searchPoster(results.get(window.start + i)) != null) artTarget++;
        lastCard = null;
        row.removeAllViews();
        rowScroll.scrollTo(0, 0);
        int w = px(214), h = px(321);
        for (int i = 0; i < window.end - window.start; i++) {
            Recs.Pick p = results.get(window.start + i);
            FrameLayout card = new FrameLayout(this);
            card.setFocusable(true);
            card.setClipToOutline(true);
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(colors.surface);
            bg.setCornerRadius(px(18));
            card.setBackground(bg);
            ImageView image = new ImageView(this);
            image.setScaleType(ImageView.ScaleType.CENTER_CROP);
            card.addView(image, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            TextView name = text(24, colors.muted, true);
            name.setText(p.title);
            name.setGravity(Gravity.CENTER);
            name.setPadding(px(16), 0, px(16), 0);
            card.addView(name, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            if (filters.scored()) {
                TextView badge = text(21, Color.WHITE, true);
                badge.setText(SearchSpec.tenths(p.rating) > 0 ? p.rating : "IMDb —");
                badge.setPadding(px(12), px(5), px(12), px(5));
                badge.setBackground(pill(0xe0161618, px(18), 0));
                FrameLayout.LayoutParams badgeLayout = new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.START);
                badgeLayout.setMargins(px(10), 0, 0, px(10));
                card.addView(badge, badgeLayout);
            }
            card.setContentDescription(p.title + (p.rating == null ? "" : ", " + p.rating));
            int index = i;
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(w, h);
            lp.rightMargin = px(30);
            row.addView(card, lp);
            card.setOnFocusChangeListener((v, has) -> {
                v.animate().scaleX(has ? 1.08f : 1f).scaleY(has ? 1.08f : 1f).translationZ(has ? px(18) : 0).setDuration(160);
                v.setForeground(has ? pill(0, px(18), colors.ink) : null);
                if (has) {
                    lastCard = v;
                    bindNearby(index);
                    preview(p);
                }
            });
            card.setOnClickListener(v -> enterActions());
        }
        if (focus) {
            View card = row.getChildAt(local);
            card.requestFocus();
            row.post(() -> {
                if (!card.hasFocus() || card.getParent() != row) return;
                int x = advancing ? card.getRight() + px(20) - rowScroll.getWidth() : card.getLeft() - px(20);
                rowScroll.scrollTo(Math.max(0, x), 0);
            });
        } else {
            bindNearby(local);
            lastCard = row.getChildAt(local);
            if (shown != results.get(window.start + local)) preview(results.get(window.start + local));
        }
    }

    private Recs.Pick focused;
    private final Runnable focusDetails = () -> {
        Recs.Pick p = focused;
        if (p == null) return;
        recs.details(p, () -> {
            if (p == shown && !isFinishing() && !isDestroyed()) show(p);
        }, () -> {
            if (p == shown && !isFinishing() && !isDestroyed()) showMetadata(p);
        });
    };

    // MARK: - The focused title

    private void showMetadata(Recs.Pick p) {
        List<String> parts = new ArrayList<>();
        if (p.rating != null) parts.add(p.rating);
        if (p.release.length() == 10) parts.add(SearchSpec.display(p.release));
        parts.add(p.kind.equals("tv") ? "Série" : "Filme");
        if (p.detailed && p.meta != null && !p.meta.isEmpty()) parts.add(p.meta.replace("Série · ", ""));
        meta.setText(TextUtils.join("  ·  ", parts));
    }

    private void show(Recs.Pick p) {
        shown = p;
        title.setText(p.title + (p.year != null && !p.year.isEmpty() ? " (" + p.year + ")" : ""));
        showMetadata(p);
        overview.setText(p.overview == null || p.overview.isEmpty() ? "Sem sinopse em português." : p.overview);
        boolean keepFocus = actions.hasFocus();
        actions.removeAllViews();
        if (!p.detailed) {
            actions.addView(note("Procurando onde assistir…"));
            return;
        }
        if (p.where == null) {
            actions.addView(button(Ui.tr("Try again"), 1f, v -> {
                p.detailed = false;
                focused = p;
                show(p);
                focusDetails.run();
            }));
        } else if (p.where.isEmpty()) {
            boolean checkMore = Recs.offersOn();
            TextView status = note(checkMore ? "Procurando onde assistir…" : Ui.tr("No offers found on the services checked."));
            actions.addView(status);
            actions.addView(button(Ui.tr("Search on YouTube"), 1f, v -> searchYouTube(p, "")));
            // Avoid spending Watchmode calls on cards passed while scrolling.
            if (checkMore) handler.postDelayed(() -> checkStores(p, status), 900);
        } else for (String[] w : p.where) actions.addView(button(w[0] + "  ·  " + w[1], w[2].isEmpty() ? 0.55f : 1f, v -> open(p, w)));
        actions.addView(button(recs.savedAction(p), 1f, v -> {
            Toast.makeText(this, recs.toggleSaved(p), Toast.LENGTH_SHORT).show();
            ((TextView) v).setText(recs.savedAction(p));
        }));
        actions.addView(button("▶  Ver trailer", 1f, v -> trailer(p)));
        if (keepFocus) for (int i = 0; i < actions.getChildCount(); i++) {
            if (actions.getChildAt(i).isFocusable()) {
                actions.getChildAt(i).requestFocus();
                break;
            }
        }
    }

    private void checkStores(Recs.Pick p, TextView status) {
        if (shown != p || status.getParent() != actions || isFinishing() || isDestroyed()) return;
        recs.options(p, offers -> {
            if (shown != p || status.getParent() != actions || isFinishing() || isDestroyed()) return;
            if (offers == null || offers.isEmpty()) {
                status.setText(Ui.tr("No offers found on the services checked."));
                return;
            }
            // Keep the existing buttons and remote focus while inserting late results.
            actions.removeView(status);
            int index = 0;
            for (Recs.Offer offer : offers) {
                String label = offer.store + "  ·  " + offer.how;
                if (!offer.prices.isEmpty()) label += "  ·  " + offer.prices;
                actions.addView(button(label, offer.pkg == null ? 0.55f : 1f, v -> openTitle(p, offer, true)), index++);
            }
        });
    }

    private void clearDetails() {
        shown = null;
        title.setText("");
        meta.setText("");
        overview.setText("");
        actions.removeAllViews();
    }

    private int linkRequest;

    private void open(Recs.Pick p, String[] w) {
        Recs.Offer offer = new Recs.Offer();
        offer.store = w[0];
        offer.how = w[1];
        offer.pkg = w[2].isEmpty() ? null : w[2];
        offer.url = w[3].isEmpty() ? null : w[3];
        openTitle(p, offer, false);
    }

    private void openTitle(Recs.Pick p, Recs.Offer offer, boolean enriched) {
        if (offer.pkg == null) {
            Toast.makeText(this, Ui.trf("{store} has no app on this TV.", "store", offer.store), Toast.LENGTH_SHORT).show();
            return;
        }
        int request = ++linkRequest;
        View source = getCurrentFocus();
        recs.titleLink(p, offer, enriched, url -> {
            if (!resumed || request != linkRequest || shown != p || source != getCurrentFocus() || isFinishing()) return;
            HomeApps.Item it = HomeApps.app(offer.pkg, offer.store, url);
            if (!HomeApps.open(this, it, null)) {
                Toast.makeText(this, Ui.trf("Couldn't open {app}.", "app", offer.store), Toast.LENGTH_SHORT).show();
            } else if (url == null) {
                Toast.makeText(this, "Sem link direto agora: abrindo o " + offer.store + ".", Toast.LENGTH_SHORT).show();
            }
        });
    }

    private void trailer(Recs.Pick p) {
        recs.trailer(p, key -> {
            if (key != null) {
                TrailerActivity.open(this, key, p.title);
                return;
            }
            searchYouTube(p, " trailer");
        });
    }

    private void searchYouTube(Recs.Pick p, String suffix) {
        String q = p.title + (TextUtils.isEmpty(p.year) ? "" : " " + p.year) + suffix;
        try {
            startActivity(new android.content.Intent(android.content.Intent.ACTION_VIEW,
                    android.net.Uri.parse("https://www.youtube.com/results?search_query=" + android.net.Uri.encode(q)))
                    .setPackage("com.google.android.youtube.tv").addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (ActivityNotFoundException | SecurityException e) {
            Toast.makeText(this, "Não consegui abrir o YouTube.", Toast.LENGTH_SHORT).show();
        }
    }

    // MARK: - Keys

    private void enterActions() {
        for (int i = 0; i < actions.getChildCount(); i++) {
            if (actions.getChildAt(i).isFocusable() && actions.getChildAt(i).requestFocus()) return;
        }
    }

    private static boolean voiceKey(int code) {
        return code == KeyEvent.KEYCODE_SEARCH || code == KeyEvent.KEYCODE_VOICE_ASSIST ||
                code == KeyEvent.KEYCODE_ASSIST;
    }

    @Override public boolean dispatchKeyEvent(KeyEvent e) {
        int code = e.getKeyCode();
        if (voiceKey(code)) {
            if (e.getAction() == KeyEvent.ACTION_UP && !e.isCanceled()) listen();
            return true;
        }
        if (e.getAction() == KeyEvent.ACTION_DOWN) {
            if (code == KeyEvent.KEYCODE_DPAD_RIGHT) {
                if (field.hasFocus() && field.getSelectionStart() == field.length()) {
                    keyboard(field, false);
                    return mic.requestFocus();
                }
                if (row.hasFocus() && row.getChildCount() > 0 && row.getChildAt(row.getChildCount() - 1).hasFocus()) {
                    ResultWindow.Right action = window.atRightEdge(results.size(), more, busy, e.getRepeatCount());
                    if (action == ResultWindow.Right.LOADED) renderAt(window.end, true);
                    else if (action == ResultWindow.Right.FETCH) more();
                    return true;
                }
            }
            if (code == KeyEvent.KEYCODE_DPAD_LEFT && row.hasFocus() && window.start > 0 && row.getChildAt(0).hasFocus()) {
                renderAt(window.start - 1, true);
                return true;
            }
            if (code == KeyEvent.KEYCODE_DPAD_UP) {
                if (actions.hasFocus()) { focusResults(); return true; }
                if (row.hasFocus()) return lastFilter.requestFocus();
                if (tools.hasFocus()) { lastFilter = getCurrentFocus(); return field.requestFocus(); }
            }
            if (code == KeyEvent.KEYCODE_DPAD_DOWN) {
                if (head.hasFocus()) {
                    keyboard(field, false);
                    return lastFilter.requestFocus();
                }
                if (tools.hasFocus()) {
                    lastFilter = getCurrentFocus();
                    if (busy) moveToFirst = true;
                    else focusResults();
                    return true;
                }
                if (row.hasFocus()) { enterActions(); return true; }
            }
        }
        return super.dispatchKeyEvent(e);
    }

    // MARK: - Helpers

    private void showPoster(Bitmap bitmap, ImageView into, TextView name, int index) {
        into.setImageBitmap(bitmap);
        name.setVisibility(View.GONE);
        if (index < 8 && ++artReady == artTarget)
            AppLog.w("search row ready=" + artTarget + " ms=" + (android.os.SystemClock.elapsedRealtime() - artStart));
    }

    private void loadPoster(String url, ImageView into, TextView name, int index) {
        Bitmap cached = POSTERS.get(url);
        if (cached != null) {
            showPoster(cached, into, name, index);
            return;
        }
        int gen = posterGeneration;
        images.execute(() -> {
            if (gen != posterGeneration || Thread.currentThread().isInterrupted()) return;
            try {
                Bitmap got = POSTERS.get(url);
                if (got == null) {
                    got = recs.searchArt(url, false);
                    POSTERS.put(url, got);
                }
                Bitmap ready = got;
                handler.post(() -> {
                    if (gen != posterGeneration || isFinishing() || !url.equals(into.getTag()) || !into.isAttachedToWindow()) return;
                    showPoster(ready, into, name, index);
                });
            } catch (Exception | OutOfMemoryError e) {
                AppLog.w("search poster: " + e.getClass().getSimpleName());
            }
        });
    }

    private TextView note(String s) {
        TextView t = text(27, colors.muted, false);
        t.setText(s);
        t.setPadding(0, px(18), px(32), px(18));
        return t;
    }

    private TextView button(String label, float alpha, View.OnClickListener click) {
        TextView b = text(26, colors.ink, true);
        b.setText(label);
        b.setFocusable(true);
        b.setAlpha(alpha);
        b.setPadding(px(36), px(18), px(36), px(18));
        b.setBackground(pill(colors.surface, px(36), 0));
        b.setOnFocusChangeListener((v, has) -> {
            v.setBackground(pill(has ? colors.ink : colors.surface, px(36), 0));
            ((TextView) v).setTextColor(has ? colors.onSelected : colors.ink);
            v.animate().scaleX(has ? 1.05f : 1f).scaleY(has ? 1.05f : 1f).setDuration(140);
        });
        b.setOnClickListener(click);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.rightMargin = px(20);
        b.setLayoutParams(lp);
        return b;
    }

    private TextView text(float size, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, px(size));
        t.setTextColor(color);
        t.setTypeface(bold ? (size >= 38 ? Ui.displaySemibold : Ui.semibold) : Ui.regular);
        t.setIncludeFontPadding(false);
        return t;
    }

    private static GradientDrawable pill(int fill, float radius, int stroke) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(radius);
        if (stroke != 0) d.setStroke(3, stroke);
        return d;
    }

    private int px(float v) {
        return Math.round(v * k);
    }

    @Override protected void onDestroy() {
        generation++;
        posterGeneration++;
        closePhone();
        if (pad != null) pad.dismiss();
        if (modal != null) modal.dismiss();
        images.shutdownNow();
        worker.shutdownNow();
        handler.removeCallbacksAndMessages(null);
        super.onDestroy();
    }
}
