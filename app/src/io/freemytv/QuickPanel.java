package io.freemytv;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.util.List;
import java.util.concurrent.Executor;

/** A temporary panel attached to the current tab. */
final class QuickPanel implements Devices.Listener {
    private final LauncherPalette colors;
    private final Activity host;
    private final HomeView home;
    private final Dialog dialog;
    private final LinearLayout list;
    private final boolean bluetooth;
    private final float scale;
    private final boolean pt = "pt".equals(Ui.language);
    private final Runnable refresh = this::refreshDevices;
    private int rows;

    QuickPanel(Activity host, HomeView home, boolean bluetooth) {
        this.host = host;
        colors = home.palette();
        this.home = home;
        this.bluetooth = bluetooth;
        scale = home.getWidth()/1920f;
        dialog = new Dialog(host);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        Window win = dialog.getWindow();
        win.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        win.setDimAmount(.32f);
        win.setGravity(Gravity.TOP | Gravity.RIGHT);
        LinearLayout panel = new LinearLayout(host);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackground(background(colors.dark ? colors.tile : 0xfff8f8f8,36));
        panel.setPadding(px(26),px(30),px(26),px(26));
        TextView title = text(bluetooth ? (pt ? "Dispositivos" : "Devices") : (pt ? "Entradas" : "Inputs"),36);
        title.setTypeface(Ui.displaySemibold);
        title.setPadding(px(16),0,0,px(24));
        panel.addView(title);
        ScrollView scroll = new ScrollView(host);
        list = new LinearLayout(host);
        list.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(list);
        panel.addView(scroll);
        dialog.setContentView(panel);
        dialog.setOnDismissListener(d -> home.removeCallbacks(refresh));
    }

    private int px(float value) { return Math.round(scale*value); }

    private GradientDrawable background(int color, float radius) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(color);
        shape.setCornerRadius(px(radius));
        return shape;
    }

    private TextView text(String label, int size) {
        TextView t = new TextView(host);
        t.setText(label);
        t.setTextSize(TypedValue.COMPLEX_UNIT_PX, size*scale);
        t.setTypeface(Ui.medium);
        t.setTextColor(colors.ink);
        t.setGravity(Gravity.CENTER_VERTICAL);
        return t;
    }

    void show(Executor worker) {
        dialog.show();
        Window win = dialog.getWindow();
        WindowManager.LayoutParams lp = win.getAttributes();
        lp.width = px(bluetooth ? 636 : 574);
        lp.height = WindowManager.LayoutParams.WRAP_CONTENT;
        lp.x = px(80);
        lp.y = px(132);
        win.setAttributes(lp);
        message(pt ? "Carregando…" : "Loading…");
        if (bluetooth) {
            if (!Devices.supported()) { message(Ui.tr("Needs Android 13 or newer")); return; }
            if (!Devices.list().isEmpty()) onDevices();
            refreshDevices();
        } else {
            worker.execute(() -> {
                List<HomeApps.Item> inputs = HomeApps.allInputs(host.getApplicationContext());
                home.post(() -> {
                    if (!dialog.isShowing()) return;
                    clear();
                    for (HomeApps.Item it : inputs) {
                        if (it.kind != HomeApps.INPUT) continue;
                        String port = "HDMI " + it.number;
                        String name = port.equals(it.label) ? port : port + " · " + it.label;
                        row(name, it.connected ? (pt ? "Conectada" : "Connected") : (pt ? "Sem sinal" : "No signal"),it);
                    }
                    if (rows == 0) message(pt ? "Nenhuma entrada HDMI encontrada." : "No HDMI inputs found.");
                    else list.getChildAt(0).requestFocus();
                });
            });
        }
    }

    void dismiss() { dialog.dismiss(); }

    private void refreshDevices() {
        if (!dialog.isShowing()) return;
        Devices.refresh(host,this,0);
        home.postDelayed(refresh,8000);
    }

    @Override public void onDevices() {
        if (!dialog.isShowing()) return;
        if (!Devices.problem().isEmpty()) { message(Devices.problem()); return; }
        List<Devices.Device> paired = Devices.list();
        if (paired.isEmpty()) { message(Ui.tr("Pair a device in the TV's settings.")); return; }
        // Keep the same views and order while the panel is open, even when a connection changes.
        if (rows == 0) clear();
        int fallback = 0;
        for (int i = list.getChildCount() - 1; i >= 0; i--) {
            DeviceRow row = (DeviceRow) list.getChildAt(i);
            boolean present = false;
            for (Devices.Device device : paired) {
                if (device.address.equals(row.getTag())) { present = true; break; }
            }
            if (!present) {
                if (row.hasFocus()) fallback = i;
                list.removeViewAt(i);
                rows--;
            }
        }
        for (Devices.Device device : paired) {
            DeviceRow row = list.findViewWithTag(device.address);
            if (row == null) {
                row = new DeviceRow(device.address);
                addRow(row,110);
            }
            row.bind(device);
        }
        if (!list.hasFocus()) list.getChildAt(Math.min(fallback, rows - 1)).requestFocus();
    }

    private final class DeviceRow extends LinearLayout {
        private final TextView name = text("",26), status = text("",21), action = text("",21);
        private final View icon;
        private Devices.Device device;
        private boolean failed;

        DeviceRow(String address) {
            super(QuickPanel.this.host);
            setTag(address);
            setGravity(Gravity.CENTER_VERTICAL);
            setPadding(px(18),0,px(22),0);
            setFocusable(true);
            icon = new View(host) {
                @Override protected void onDraw(Canvas c) {
                    if (device != null) Symbols.draw(host, c, device.symbol, getWidth()/2f, getHeight()/2f,
                            40 * scale, DeviceRow.this.isFocused() ? colors.onSelected : colors.ink);
                }
            };
            addView(icon,new LayoutParams(px(56),px(56)));
            LinearLayout labels = new LinearLayout(host);
            labels.setOrientation(VERTICAL);
            labels.setPadding(px(16),0,px(8),0);
            name.setSingleLine();
            name.setEllipsize(TextUtils.TruncateAt.END);
            name.setTypeface(Ui.displaySemibold);
            labels.addView(name);
            labels.addView(status);
            addView(labels,new LayoutParams(0,-2,1));
            addView(action);
            setOnFocusChangeListener((v,focused) -> paintRow());
            setOnClickListener(v -> {
                if (device != null && device.state == Devices.IDLE) Devices.toggle(host,device,QuickPanel.this);
            });
        }

        void bind(Devices.Device next) {
            if (device == next) return;
            if (device != null && device.state != Devices.IDLE && next.state == Devices.IDLE)
                failed = (device.state == Devices.CONNECTING) != next.connected;
            else if (device == null || next.state != Devices.IDLE || device.connected != next.connected)
                failed = false;
            device = next;
            name.setText(next.name);
            status.setText(failed ? (pt ? "Não foi possível. Tente de novo." : "Failed. Try again.") : next.status());
            action.setText(next.connected ? (pt ? "Desconectar" : "Disconnect") : (pt ? "Conectar" : "Connect"));
            paintRow();
        }

        private void paintRow() {
            boolean focused = isFocused();
            setBackground(background(focused ? colors.ink : colors.surface,22));
            name.setTextColor(focused ? colors.onSelected : colors.ink);
            status.setTextColor(focused ? colors.onSelected : colors.muted);
            action.setTextColor(colors.onSelected);
            action.setVisibility(focused && device != null && device.state == Devices.IDLE ? VISIBLE : GONE);
            icon.invalidate();
        }
    }

    private void addRow(View box, int height) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1,px(height));
        if (rows++ > 0) lp.topMargin = px(10);
        list.addView(box,lp);
    }

    private void clear() { list.removeAllViews(); rows=0; }
    private void message(String value) {
        clear();
        TextView t = text(value,25);
        t.setPadding(px(16),px(8),px(16),px(16));
        list.addView(t);
    }

    private void row(String label, String state, HomeApps.Item input) {
        LinearLayout box = new LinearLayout(host);
        box.setGravity(Gravity.CENTER_VERTICAL);
        box.setPadding(px(22),0,px(22),0);
        TextView name = text(label,26), detail = text(state,21);
        name.setSingleLine();
        name.setEllipsize(TextUtils.TruncateAt.END);
        detail.setPadding(px(14),0,0,0);
        detail.setTextColor(colors.muted);
        box.addView(name,new LinearLayout.LayoutParams(0,-2,1));
        box.addView(detail);
        box.setBackground(background(colors.surface,22));
        if (input != null) {
            box.setFocusable(true);
            box.setOnFocusChangeListener((v,focus) -> {
                v.setBackground(background(focus ? colors.ink : colors.surface,22));
                name.setTextColor(focus ? colors.onSelected : colors.ink);
                detail.setTextColor(focus ? colors.onSelected : colors.muted);
            });
            box.setOnClickListener(v -> {
                dismiss();
                if (!HomeApps.open(host, input, null)) home.showToast(Ui.trf("Couldn't open {app}.","app",label));
            });
        }
        addRow(box,88);
    }
}
