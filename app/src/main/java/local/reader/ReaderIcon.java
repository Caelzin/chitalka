package local.reader;

import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;

final class ReaderIcon extends Drawable {
    enum Kind { BOOKMARK, INFO, MORE }

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Kind kind;

    ReaderIcon(Kind kind) {
        this.kind = kind;
        paint.setStrokeWidth(1.7f);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeJoin(Paint.Join.ROUND);
        paint.setColor(Color.rgb(65, 53, 38));
        paint.setStyle(Paint.Style.STROKE);
    }

    @Override public void draw(Canvas canvas) {
        Rect bounds = getBounds();
        canvas.save();
        canvas.translate(bounds.left, bounds.top);
        canvas.scale(bounds.width() / 24f, bounds.height() / 24f);
        if (kind == Kind.INFO) {
            canvas.drawCircle(12, 12, 8.5f, paint);
            canvas.drawLine(12, 11, 12, 16, paint);
            canvas.drawPoint(12, 8, paint);
        } else if (kind == Kind.MORE) {
            paint.setStyle(Paint.Style.FILL);
            canvas.drawCircle(12, 5, 2, paint);
            canvas.drawCircle(12, 12, 2, paint);
            canvas.drawCircle(12, 19, 2, paint);
            paint.setStyle(Paint.Style.STROKE);
        } else {
            Path outline = new Path();
            outline.moveTo(6, 4);
            outline.lineTo(18, 4);
            outline.lineTo(18, 20);
            outline.lineTo(12, 16);
            outline.lineTo(6, 20);
            outline.close();
            canvas.drawPath(outline, paint);
        }
        canvas.restore();
    }

    @Override public void setAlpha(int alpha) {
        paint.setAlpha(alpha);
    }

    @Override public void setColorFilter(ColorFilter filter) {
        paint.setColorFilter(filter);
    }

    @Override public int getOpacity() {
        return PixelFormat.TRANSLUCENT;
    }
}
