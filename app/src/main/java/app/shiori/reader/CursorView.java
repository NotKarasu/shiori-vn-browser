package app.shiori.reader;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.view.View;

/** Draws the virtual cursor above the page without touching the page itself. */
final class CursorView extends View {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    float x, y;
    boolean shown;

    CursorView(Context context) {
        super(context);
        setFocusable(false);
    }

    void moveTo(float nx, float ny) {
        x = nx;
        y = ny;
        invalidate();
    }

    void show(boolean value) {
        shown = value;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        if (!shown) return;
        float d = getResources().getDisplayMetrics().density;
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(Color.argb(170, 255, 143, 177));
        canvas.drawCircle(x, y, 9 * d, paint);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(2 * d);
        paint.setColor(Color.WHITE);
        canvas.drawCircle(x, y, 9 * d, paint);
    }
}
