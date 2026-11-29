package app.danielphan2003.patches.zalo;

import android.view.View;
import android.view.ViewGroup;
import java.util.Collections;
import java.util.Set;
import java.util.WeakHashMap;

/** Hides an ad view so it takes no space, and keeps it hidden when Zalo rebinds or re-lays it out. */
@SuppressWarnings("unused")
public final class AdViews {
    private static final Set<View> WATCHED =
        Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));

    private AdViews() {
    }

    public static void hide(View view) {
        if (view == null) {
            return;
        }
        collapse(view);
        if (!WATCHED.add(view)) {
            return;
        }
        view.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override
            public void onViewAttachedToWindow(View v) {
                collapse(v);
            }

            @Override
            public void onViewDetachedFromWindow(View v) {
            }
        });
        view.addOnLayoutChangeListener((v, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
            if (v.getVisibility() != View.GONE || bottom - top > 0) {
                v.post(() -> collapse(v));
            }
        });
    }

    private static void collapse(View view) {
        if (view.getVisibility() != View.GONE) {
            view.setVisibility(View.GONE);
        }
        view.setMinimumHeight(0);
        ViewGroup.LayoutParams lp = view.getLayoutParams();
        if (lp == null) {
            return;
        }
        boolean changed = false;
        if (lp.height != 0) {
            lp.height = 0;
            changed = true;
        }
        if (lp instanceof ViewGroup.MarginLayoutParams) {
            ViewGroup.MarginLayoutParams mlp = (ViewGroup.MarginLayoutParams) lp;
            if (mlp.topMargin != 0 || mlp.bottomMargin != 0) {
                mlp.topMargin = 0;
                mlp.bottomMargin = 0;
                changed = true;
            }
        }
        if (changed) {
            view.setLayoutParams(lp);
        }
    }
}
