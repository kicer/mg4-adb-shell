package com.kicer.adbshell;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.text.Layout;
import android.util.AttributeSet;
import android.widget.EditText;

/**
 * 带行号的 EditText：行号画在左侧 padding 区，随内容一起滚动。
 */
public class LineNumberEditText extends EditText {

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private int gutter;

    public LineNumberEditText(Context c, AttributeSet a) {
        super(c, a);
        paint.setColor(0xFF8B949E);
        paint.setTextSize(getTextSize() * 0.72f);
        paint.setTypeface(Typeface.MONOSPACE);
        paint.setTextAlign(Paint.Align.RIGHT);
        gutter = (int) dp(30);
        setPadding(gutter, getPaddingTop(), getPaddingRight(), getPaddingBottom());
    }

    private float dp(float v) {
        return v * getResources().getDisplayMetrics().density;
    }

    public void refreshGutter() {
        int lines = 1;
        CharSequence t = getText();
        if (t != null) {
            for (int i = 0; i < t.length(); i++) {
                if (t.charAt(i) == '\n') {
                    lines++;
                }
            }
        }
        int want = (int) dp(14) + (int) paint.measureText(String.valueOf(Math.max(lines, 9)));
        if (want != gutter) {
            gutter = want;
            setPadding(gutter, getPaddingTop(), getPaddingRight(), getPaddingBottom());
            invalidate();
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        Layout layout = getLayout();
        if (layout != null) {
            // 字号可能在代码里 setTextSize 过，绘制时同步一下
            paint.setTextSize(getTextSize() * 0.72f);
            int top = getExtendedPaddingTop();
            int scrollY = getScrollY();
            int first = layout.getLineForVertical(Math.max(scrollY - top, 0));
            int last = layout.getLineForVertical(scrollY - top + getHeight());
            int count = layout.getLineCount();
            if (last >= count) {
                last = count - 1;
            }
            CharSequence text = getText();
            int tlen = text.length();
            float x = gutter - dp(6);
            int logical = 0;
            for (int i = 0; i <= last; i++) {
                int start = layout.getLineStart(i);
                // 只有真正换行（\n）或开头才算新的一条，自动折行不算
                boolean newLine = start == 0
                        || (start > 0 && start <= tlen && text.charAt(start - 1) == '\n');
                if (newLine) {
                    logical++;
                }
                if (i < first || !newLine) {
                    continue;
                }
                // canvas 在 onDraw 前已 translate(-scrollX,-scrollY)，这里不要再减
                int baseline = layout.getLineBaseline(i) + top;
                canvas.drawText(String.valueOf(logical), x, baseline, paint);
            }
        }
        super.onDraw(canvas);
    }
}
