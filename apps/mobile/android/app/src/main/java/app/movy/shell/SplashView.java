package app.movy.shell;

import android.content.Context;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * Native launch splash: black, icon (scale/fade-in), app name, tagline; credit and version at the bottom.
 * Never waits for the network. The red spinner appears only when the splash is still up after 400 ms.
 */
public final class SplashView extends FrameLayout {
    private static final long SPINNER_DELAY_MS = 400;
    private static final long FADE_OUT_MS = 220;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final SpinnerView spinner;
    private final TextView status;
    private boolean dismissed;

    public SplashView(Context ctx, String appName, LiveConfig cfg, String versionName, int build, boolean showCfg) {
        super(ctx);
        setBackgroundColor(Ui.BLACK);
        setClickable(true); // swallow touches while up

        LinearLayout center = new LinearLayout(ctx);
        center.setOrientation(LinearLayout.VERTICAL);
        center.setGravity(Gravity.CENTER);
        addView(center, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        ImageView icon = new ImageView(ctx);
        int resId = ctx.getResources().getIdentifier("splash_icon", "drawable", ctx.getPackageName());
        if (resId != 0) icon.setImageResource(resId);
        boolean shortWindow = ctx.getResources().getConfiguration().screenHeightDp < 480; // phone landscape
        int size = Ui.dp(ctx, (shortWindow ? 80 : 112) * (Ui.isTv(ctx) ? 1.3f : 1f));
        center.addView(icon, new LinearLayout.LayoutParams(size, size));
        icon.setScaleX(0.86f);
        icon.setScaleY(0.86f);
        icon.setAlpha(0f);
        icon.animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(480).setInterpolator(new DecelerateInterpolator()).start();

        TextView name = text(ctx, appName, 28, Ui.WHITE, true);
        LinearLayout.LayoutParams np = new LinearLayout.LayoutParams(-2, -2);
        np.topMargin = Ui.dp(ctx, 18);
        center.addView(name, np);
        Ui.fadeIn(name, 160, Ui.dp(ctx, 6));

        if (!cfg.tagline.isEmpty()) {
            TextView tag = text(ctx, cfg.tagline, 15, UiTokens.MP_INK_MUTED, false);
            LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(-2, -2);
            tp.topMargin = Ui.dp(ctx, 6);
            center.addView(tag, tp);
            Ui.fadeIn(tag, 260, Ui.dp(ctx, 6));
        }

        spinner = new SpinnerView(ctx);
        spinner.setVisibility(View.INVISIBLE);
        LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(Ui.dp(ctx, 36), Ui.dp(ctx, 36));
        sp.topMargin = Ui.dp(ctx, shortWindow ? 16 : 28);
        center.addView(spinner, sp);

        status = text(ctx, "", 13, UiTokens.MP_INK_FAINT, false);
        status.setVisibility(View.GONE);
        LinearLayout.LayoutParams stp = new LinearLayout.LayoutParams(-2, -2);
        stp.topMargin = Ui.dp(ctx, 12);
        center.addView(status, stp);

        LinearLayout foot = new LinearLayout(ctx);
        foot.setOrientation(LinearLayout.VERTICAL);
        foot.setGravity(Gravity.CENTER_HORIZONTAL);
        if (!cfg.credit.isEmpty()) foot.addView(text(ctx, ctx.getString(R.string.movy_splash_by, cfg.credit), 12, Ui.MUTED, false));
        String ver = ctx.getString(R.string.movy_version, versionName, build);
        if (showCfg && cfg.contentVersion > 0) ver += ctx.getString(R.string.movy_cfg_suffix, cfg.contentVersion);
        foot.addView(text(ctx, ver, 11, UiTokens.MP_INK_FAINT, false));
        LayoutParams fp = new LayoutParams(-1, -2, Gravity.BOTTOM);
        fp.bottomMargin = Ui.dp(ctx, 22);
        addView(foot, fp);
        Ui.fadeIn(foot, 320, 0);

        main.postDelayed(() -> {
            if (!dismissed) spinner.setVisibility(View.VISIBLE);
        }, SPINNER_DELAY_MS);
    }

    private static TextView text(Context c, String s, float sp, int color, boolean bold) {
        TextView t = new TextView(c);
        t.setText(s);
        t.setTextSize(sp * Ui.textScale(c));
        t.setTextColor(color);
        t.setGravity(Gravity.CENTER);
        t.setTypeface(bold ? Typeface.create("sans-serif-medium", Typeface.BOLD) : Typeface.create("sans-serif", Typeface.NORMAL));
        t.setLetterSpacing(bold ? 0.02f : 0f);
        return t;
    }

    /** A subtle line under the spinner (first-run warm-up); an empty text hides it. */
    public void setStatus(String text) {
        if (dismissed) return;
        status.setText(text);
        status.setVisibility(text == null || text.isEmpty() ? View.GONE : View.VISIBLE);
    }

    /** Fades out and removes itself from its parent; {@code after} runs once gone. */
    public void dismiss(Runnable after) {
        if (dismissed) return;
        dismissed = true;
        main.removeCallbacksAndMessages(null);
        animate().alpha(0f).setDuration(FADE_OUT_MS).withEndAction(() -> {
            if (getParent() instanceof ViewGroup) ((ViewGroup) getParent()).removeView(this);
            if (after != null) after.run();
        }).start();
    }

    public boolean isDismissed() {
        return dismissed;
    }
}
