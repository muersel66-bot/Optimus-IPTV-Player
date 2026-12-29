package tr.optimus.iptv;

import android.app.Activity;
import android.content.Context;
import android.os.Build;
import android.view.Display;
import android.view.WindowManager;

/**
 * Kare hızı eşleştirme (VRR / otomatik yenileme hızı): ekranın yenileme hızını yayının kare hızına (24, 25, 30, 50, 60...)
 * en iyi uyan moda ayarlar. Böylece görüntü akıcı olur, kare atlama (judder) azalır.
 * Ayar: sinyal.vrr (varsayılan açık).
 */
final class Vrr {
    private Vrr() { }

    static boolean enabled(Context c) {
        try {
            return !"0".equals(c.getSharedPreferences("optimus_kv", Context.MODE_PRIVATE).getString("sinyal.vrr", "1"));
        } catch (Throwable e) {
            return true;
        }
    }

    /** Ekran için, çözünürlüğü koruyarak fps'e en uygun yenileme hızlı modu seçer. Seçilen yenileme hızını (Hz) döndürür; değişmediyse 0. */
    static float match(Activity a, float fps) {
        try {
            if (Build.VERSION.SDK_INT < 23 || fps < 10f || fps > 125f || !enabled(a)) return 0f;
            Display d = a.getWindowManager().getDefaultDisplay();
            Display.Mode[] modes = d.getSupportedModes();
            if (modes == null || modes.length < 2) return 0f;
            WindowManager.LayoutParams lp = a.getWindow().getAttributes();
            Display.Mode base = d.getMode();
            if (lp.preferredDisplayModeId != 0) {
                for (Display.Mode m : modes) {
                    if (m.getModeId() == lp.preferredDisplayModeId) {
                        base = m;
                        break;
                    }
                }
            }
            Display.Mode best = null;
            float bestErr = 1e9f;
            int bestK = 99;
            for (Display.Mode m : modes) {
                if (m.getPhysicalWidth() != base.getPhysicalWidth() || m.getPhysicalHeight() != base.getPhysicalHeight()) continue;
                float r = m.getRefreshRate();
                int k = Math.max(1, Math.round(r / fps));
                float err = Math.abs(r - k * fps) / fps; // 0 = tam katı
                // daha küçük hata, eşitse daha düşük kat (ör. 24 fps için 24 Hz, 120 Hz değil)
                if (err < bestErr - 0.002f || (Math.abs(err - bestErr) <= 0.002f && k < bestK)) {
                    best = m;
                    bestErr = err;
                    bestK = k;
                }
            }
            if (best == null) return 0f;
            if (lp.preferredDisplayModeId == best.getModeId()) return 0f;
            if (lp.preferredDisplayModeId == 0 && best.getModeId() == d.getMode().getModeId()) return 0f;
            lp.preferredDisplayModeId = best.getModeId();
            a.getWindow().setAttributes(lp);
            return best.getRefreshRate();
        } catch (Throwable e) {
            return 0f;
        }
    }
}
