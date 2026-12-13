package com.skk.manga;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.view.View;

import java.util.ArrayList;
import java.util.List;

final class OverlayView extends View {
    private List<Gemini.Bubble> bubbles = new ArrayList<>();
    private int screenW, screenH;
    private final Paint background = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint textPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);

    OverlayView(Context context) {
        super(context);
        background.setColor(Color.WHITE);
        textPaint.setColor(Color.BLACK);
        textPaint.setFakeBoldText(true);
    }

    void show(List<Gemini.Bubble> list, int w, int h) {
        bubbles = list;
        screenW = w;
        screenH = h;
        invalidate();
    }

    /** Area a bubble is painted on, in screen pixels. */
    RectF rectOf(Gemini.Bubble b, int w, int h) {
        float d = getResources().getDisplayMetrics().density;
        float cx = (b.left + b.right) / 2 * w;
        float cy = (b.top + b.bottom) / 2 * h;
        // vertical Japanese bubbles are narrow, so widen them for horizontal Korean
        float bw = Math.max((b.right - b.left) * w, 80 * d);
        float bh = Math.max((b.bottom - b.top) * h, 30 * d);
        return new RectF(cx - bw / 2, cy - bh / 2, cx + bw / 2, cy + bh / 2);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        float d = getResources().getDisplayMetrics().density;
        int[] origin = new int[2];
        getLocationOnScreen(origin);
        canvas.translate(-origin[0], -origin[1]);
        for (Gemini.Bubble b : bubbles) {
            RectF r = rectOf(b, screenW, screenH);
            canvas.drawRoundRect(r, 8 * d, 8 * d, background);
            int width = Math.max(1, (int) (r.width() - 6 * d));
            float size = 17 * d;
            StaticLayout layout;
            while (true) {
                textPaint.setTextSize(size);
                layout = StaticLayout.Builder.obtain(b.text, 0, b.text.length(), textPaint, width)
                        .setAlignment(Layout.Alignment.ALIGN_CENTER).build();
                if (layout.getHeight() <= r.height() || size <= 9 * d) break;
                size -= d;
            }
            canvas.save();
            canvas.translate(r.left + 3 * d, r.centerY() - layout.getHeight() / 2f);
            layout.draw(canvas);
            canvas.restore();
        }
    }
}
