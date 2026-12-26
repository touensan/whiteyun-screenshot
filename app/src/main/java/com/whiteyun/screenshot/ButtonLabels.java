package com.whiteyun.screenshot;

import android.text.TextUtils;
import android.util.TypedValue;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Keeps button labels on one line in every language. */
final class ButtonLabels {
    private static final int MIN_TEXT_SP = 9;

    private ButtonLabels() {
    }

    /** Shrinks a label that is too wide for its button instead of breaking or cutting it. */
    static void singleLine(Button button) {
        button.setAllCaps(false);
        button.setMaxLines(1);
        button.setEllipsize(TextUtils.TruncateAt.END);
        float density = button.getResources().getDisplayMetrics().density;
        int side = Math.round(10 * density);
        // No vertical padding: the label is centered anyway, and in a low button it would be shrunk to fit the height.
        button.setPadding(side, 0, side, 0);
        int maxSize = Math.round(button.getTextSize());
        int minSize = Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_SP, MIN_TEXT_SP, button.getResources().getDisplayMetrics()));
        if (maxSize > minSize) {
            button.setAutoSizeTextTypeUniformWithConfiguration(minSize, maxSize, 1, TypedValue.COMPLEX_UNIT_PX);
        }
    }

    /** Shares a narrow row by label width, so that a long label gets more room than a short one. */
    static void shareWidth(LinearLayout row) {
        float density = row.getResources().getDisplayMetrics().density;
        for (int i = 0; i < row.getChildCount(); i++) {
            View child = row.getChildAt(i);
            child.setPadding(Math.round(2 * density), child.getPaddingTop(),
                    Math.round(2 * density), child.getPaddingBottom());
            LinearLayout.LayoutParams params = (LinearLayout.LayoutParams) child.getLayoutParams();
            params.width = 0;
            params.setMarginEnd(0);
            // 12 dp: the padding above and the space that the button background keeps around itself.
            params.weight = textWidth((TextView) child) + 12 * density;
        }
    }

    /** Width that shows each of the labels on one line. */
    static int widthFor(Button button, int minWidth, int sidePadding, int... labels) {
        float width = 0;
        for (int label : labels) {
            width = Math.max(width, button.getPaint().measureText(button.getResources().getString(label)));
        }
        return Math.max(minWidth, (int) Math.ceil(width) + 2 * sidePadding);
    }

    private static float textWidth(TextView view) {
        return view.getPaint().measureText(view.getText().toString());
    }
}
