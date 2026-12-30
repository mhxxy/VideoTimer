package cn.orca.vtimer;

import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;
import android.text.InputFilter;
import android.text.method.DigitsKeyListener;
import android.widget.EditText;
import android.widget.LinearLayout;

import java.io.IOException;
import java.util.Collections;
import java.util.List;

/** Keep the photo destination separate from the current video draft. */
final class PhotoPicker {
    interface Selection {
        void select(String id, String name, String location);
    }

    private final Panel screen;
    private final Selection picked;
    private AlertDialog waiting;
    private String lastIp = "";

    PhotoPicker(Panel screen, Selection picked) {
        this.screen = screen;
        this.picked = picked;
    }

    static String displayName(Context app, Uri photo) {
        String column = OpenableColumns.DISPLAY_NAME;
        try (Cursor c = app.getContentResolver().query(photo, new String[]{column}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                String name = c.getString(c.getColumnIndexOrThrow(column));
                if (name != null && !name.trim().isEmpty()) return name.trim();
            }
        } catch (RuntimeException ignored) {
            // Providers may supply an image stream without a display name.
        }
        return "所选图片";
    }

    void show() {
        new AlertDialog.Builder(screen).setTitle("选择投放电视")
            .setItems(new String[]{"搜索同一 Wi-Fi 下的电视", "手动输入电视 IP"}, (d, n) -> {
                if (n == 0) search(null);
                else enterAddress();
            }).setNegativeButton("取消", null).show();
    }

    private void enterAddress() {
        LinearLayout form = screen.box(false);
        form.setPadding(screen.d(22), screen.d(12), screen.d(22), 0);
        EditText ip = new EditText(screen);
        ip.setSingleLine();
        ip.setKeyListener(DigitsKeyListener.getInstance("0123456789."));
        ip.setFilters(new InputFilter[]{new InputFilter.LengthFilter(15)});
        ip.setHint("例如 192.168.1.100");
        ip.setText(lastIp);
        ip.setSelectAllOnFocus(true);
        screen.add(form, ip, 0);
        AlertDialog dialog = new AlertDialog.Builder(screen).setTitle("电视的设备 IP")
            .setView(form).setPositiveButton("检测连接", null).setNegativeButton("取消", null).show();
        dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener(v -> {
            try {
                lastIp = TvDiscovery.literal(ip.getText().toString().trim()).getHostAddress();
                dialog.dismiss();
                search(lastIp);
            } catch (IOException invalid) {
                ip.setError("请输入完整的局域网 IPv4 地址");
            }
        });
    }

    private void search(String address) {
        Context app = screen.getApplicationContext();
        AlertDialog dialog = new AlertDialog.Builder(screen)
            .setTitle(address == null ? "正在搜索电视" : "正在检测 " + address)
            .setMessage("请打开电视，并让手机和电视连接同一网络。")
            .setNegativeButton("取消", null).show();
        waiting = dialog;
        Thread scan = new Thread(() -> {
            try {
                TvDiscovery.Report report = new TvDiscovery.Report();
                List<TvDiscovery.Device> devices = address == null ? TvDiscovery.find(app) :
                    Collections.singletonList(TvDiscovery.verify(TvDiscovery.directed(app, address, report), report));
                if (devices.isEmpty()) throw new IOException("请确认已开启电视的 DLNA 投屏功能，或输入电视 IP 检测。");
                String[] names = new String[devices.size()];
                for (int i = 0; i < names.length; i++) {
                    TvDiscovery.Device tv = devices.get(i);
                    names[i] = tv.name + "\n" + tv.tvIp.getHostAddress();
                }
                screen.runOnUiThread(() -> {
                    if (!finishSearch(dialog)) return;
                    new AlertDialog.Builder(screen).setTitle("选择投放电视").setItems(names, (d, n) -> {
                        TvDiscovery.Device tv = devices.get(n);
                        picked.select(tv.id, tv.name, tv.location);
                    }).setNegativeButton("取消", null).show();
                });
            } catch (IOException | RuntimeException e) {
                String reason = e.getMessage();
                screen.runOnUiThread(() -> {
                    if (!finishSearch(dialog)) return;
                    new AlertDialog.Builder(screen).setTitle("没有找到可用的电视")
                        .setMessage(reason != null && reason.matches("(?s).*[一-龥].*") ? reason :
                            "请检查电视投屏功能和手机的 Wi-Fi 连接。")
                        .setNegativeButton("返回", null)
                        .setNeutralButton("输入 IP", (d, n) -> enterAddress())
                        .setPositiveButton("重试", (d, n) -> search(address)).show();
                });
            }
        }, "Photo-TV-selection");
        dialog.setOnDismissListener(d -> scan.interrupt());
        scan.start();
    }

    private boolean finishSearch(AlertDialog dialog) {
        if (waiting != dialog || !dialog.isShowing() || screen.isDestroyed() || screen.isFinishing()) return false;
        cancel();
        return true;
    }

    void cancel() {
        if (waiting != null) waiting.dismiss();
        waiting = null;
    }
}
