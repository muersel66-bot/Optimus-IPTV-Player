package tr.optimus.iptv;

import android.os.Handler;
import android.os.Looper;
import android.view.KeyEvent;

/**
 * TV kumandası ile kanal atlama (VLC / ExoPlayer tam ekranı): rakam tuşlarıyla kanal numarası girme (1-4 hane, TAMAM ile hemen git),
 * Son kanal tuşu ve Exo'da kanal +/- tuşları. Yalnızca canlı yayında (kanal listesi gönderilmişse) çalışır.
 */
final class Remote {

    interface Say {
        void show(String text);
    }

    private final Say say;
    private final Handler h = new Handler(Looper.getMainLooper());
    private final StringBuilder buf = new StringBuilder();
    private final Runnable go = new Runnable() {
        @Override
        public void run() {
            commit();
        }
    };

    Remote(Say s) {
        say = s;
    }

    private static int digit(int k) {
        if (k >= KeyEvent.KEYCODE_0 && k <= KeyEvent.KEYCODE_9) return k - KeyEvent.KEYCODE_0;
        if (k >= KeyEvent.KEYCODE_NUMPAD_0 && k <= KeyEvent.KEYCODE_NUMPAD_9) return k - KeyEvent.KEYCODE_NUMPAD_0;
        return -1;
    }

    private void commit() {
        h.removeCallbacks(go);
        if (buf.length() == 0) return;
        String n = buf.toString();
        buf.setLength(0);
        say.show("Kanal " + n + " açılıyor…");
        MainActivity.js("window.__goNum&&window.__goNum('" + n + "')");
    }

    void zap(int d) {
        say.show("Kanal değişiyor…");
        MainActivity.js("window.__zap&&window.__zap(" + d + ")");
    }

    /** Ayar: "Kumanda ile kanal değiştirme" = sağ/sol (web ayarı sinyal.rcaxis = lr). Yukarı/aşağı bu durumda kanal listesini açar. */
    static boolean lrMode() {
        try {
            MainActivity m = MainActivity.self;
            if (m == null) return false;
            return "lr".equals(m.getSharedPreferences("optimus_kv", 0).getString("sinyal.rcaxis", ""));
        } catch (Throwable t) {
            return false;
        }
    }

    boolean handle(KeyEvent e) {
        return handle(e, false);
    }

    /** true = tuş tüketildi. ctl = kontrol çubuğu görünüyor (yön tuşları düğmelerde gezinir, kanal atlamaz). */
    boolean handle(KeyEvent e, boolean ctl) {
        if (!ChannelPanel.available()) return false;
        int k = e.getKeyCode();
        int d = digit(k);
        if (d >= 0) {
            if (e.getAction() == KeyEvent.ACTION_DOWN && e.getRepeatCount() == 0) {
                if (buf.length() >= 4) buf.setLength(0);
                buf.append(d);
                say.show("Kanal: " + buf);
                h.removeCallbacks(go);
                h.postDelayed(go, 1600);
            }
            return true;
        }
        if (buf.length() > 0 && (k == KeyEvent.KEYCODE_DPAD_CENTER || k == KeyEvent.KEYCODE_ENTER || k == KeyEvent.KEYCODE_NUMPAD_ENTER)) {
            if (e.getAction() == KeyEvent.ACTION_DOWN) commit();
            return true;
        }
        if (k == KeyEvent.KEYCODE_LAST_CHANNEL) {
            if (e.getAction() == KeyEvent.ACTION_DOWN && e.getRepeatCount() == 0) {
                say.show("Önceki kanal…");
                MainActivity.js("window.__rc&&window.__rc('last')");
            }
            return true;
        }
        if (!ctl && (k == KeyEvent.KEYCODE_DPAD_LEFT || k == KeyEvent.KEYCODE_DPAD_RIGHT) && lrMode()) {
            if (e.getAction() == KeyEvent.ACTION_DOWN && e.getRepeatCount() == 0) zap(k == KeyEvent.KEYCODE_DPAD_RIGHT ? 1 : -1);
            return true;
        }
        return false;
    }

    void cancel() {
        h.removeCallbacks(go);
        buf.setLength(0);
    }
}
