package cn.orca.vtimer;

import org.w3c.dom.Element;
import org.w3c.dom.Node;
import java.io.IOException;

/** One renderer's optional Master channel. Called serially on the TV worker. */
final class TvVolume {
    final String[] controls, descriptions;
    private final String service;
    private String selected;
    private boolean volumeRead, muteRead, rangeLoaded;
    private int minimum, maximum = 100, step = 1;

    TvVolume(String control, String service, String scpd) {
        this(new String[]{control}, service,
                scpd == null || scpd.isEmpty() ? new String[0] : new String[]{scpd});
    }

    TvVolume(String[] controls, String service, String[] descriptions) {
        this.controls = controls.clone();
        this.service = service;
        this.descriptions = descriptions.clone();
    }

    // Only read-only queries may try an alternate corrected address. Never
    // replay a write after a timeout, even if a TV advertised multiple ports.
    private String read(String action) throws IOException {
        if (selected != null) return TvTransport.render(selected, service, action, 0);
        IOException failure = new IOException("电视不支持此音量操作");
        for (String control : controls) {
            if (Thread.currentThread().isInterrupted()) throw new IOException("已取消音量操作");
            try {
                String value = TvTransport.render(control, service, action, 0);
                if (value.isEmpty()) throw new IOException("电视未返回音量状态");
                selected = control;
                return value;
            } catch (IOException unsupported) {
                failure = unsupported;
            }
        }
        throw failure;
    }

    int getVolume() throws IOException {
        volumeRead = false;
        int raw = number(read("GetVolume"));
        if (!rangeLoaded) {
            loadRange();
            rangeLoaded = true;
        }
        validate(raw);
        volumeRead = true;
        return raw;
    }

    void setVolume(int raw) throws IOException {
        if (!volumeRead) getVolume();
        validate(raw);
        TvTransport.render(selected, service, "SetVolume", raw);
    }

    boolean getMute() throws IOException {
        muteRead = false;
        String value = read("GetMute");
        boolean on = "1".equals(value) || "true".equalsIgnoreCase(value) || "yes".equalsIgnoreCase(value);
        if (!on && !"0".equals(value) && !"false".equalsIgnoreCase(value) && !"no".equalsIgnoreCase(value))
            throw new IOException("电视未返回有效的静音状态");
        muteRead = true;
        return on;
    }

    void setMute(boolean enabled) throws IOException {
        if (!muteRead) getMute();
        TvTransport.render(selected, service, "SetMute", enabled ? 1 : 0);
    }

    int toPercent(int raw) {
        int value = Math.max(minimum, Math.min(raw, maximum)) - minimum;
        return (int)Math.round(100.0 * value / (maximum - minimum));
    }

    int toRaw(int percent) {
        int steps = (maximum - minimum) / step;
        int bounded = Math.max(0, Math.min(percent, 100));
        return minimum + step * (int)Math.round(bounded * steps / 100.0);
    }

    private static int number(String text) throws IOException {
        if (text.matches("[0-9]{1,5}")) {
            int n = Integer.parseInt(text);
            if (n <= 65535) return n; // UPnP Volume has type ui2, distinct from VolumeDB.
        }
        throw new IOException("电视未返回有效的音量值");
    }

    private void validate(int raw) throws IOException {
        if (raw < minimum || raw > maximum || (raw - minimum) % step != 0)
            throw new IOException("音量值与电视支持的范围不符");
    }

    // SCPD is optional on some TVs. Only accept the 0..100 fallback if the
    // actual reading is in that range. Never guess over an explicit bad range.
    private void loadRange() throws IOException {
        for (String description : descriptions) {
            Element root;
            try {
                root = TvDiscovery.document(TvTransport.description(description));
            } catch (IOException unavailable) {
                if (Thread.currentThread().isInterrupted()) throw unavailable;
                continue;
            }
            if (!TvDiscovery.tag(root, "scpd")) continue;
            Element table = TvDiscovery.child(root, "serviceStateTable");
            if (table == null) continue;
            for (Node n = table.getFirstChild(); n != null; n = n.getNextSibling()) {
                if (!TvDiscovery.tag(n, "stateVariable")) continue;
                Element variable = (Element)n;
                if (!"Volume".equalsIgnoreCase(TvDiscovery.text(variable, "name"))) continue;
                Element range = TvDiscovery.child(variable, "allowedValueRange");
                if (range == null) return;
                int low = number(TvDiscovery.text(range, "minimum"));
                int high = number(TvDiscovery.text(range, "maximum"));
                int stride = TvDiscovery.child(range, "step") == null ? 1 : number(TvDiscovery.text(range, "step"));
                if (stride < 1 || high - low < stride) throw new IOException("电视音量范围无效");
                minimum = low;
                step = stride;
                maximum = high - (high - low) % stride;
                return;
            }
        }
    }
}
