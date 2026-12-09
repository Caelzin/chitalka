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
    enum Kind { BOOKMARK, INFO, MORE, SEARCH, FILTER, HISTORY, DOWNLOAD, OFFLINE_SLOT, LOADING_OFFLINE, SAVED_OFFLINE, NETWORK, DEVICE, CLOSE }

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
        } else if (kind == Kind.SEARCH) {
            canvas.drawCircle(10, 10, 5.5f, paint);
            canvas.drawLine(14, 14, 20, 20, paint);
        } else if (kind == Kind.FILTER) {
            canvas.drawLine(4, 6, 20, 6, paint);
            canvas.drawLine(7, 12, 17, 12, paint);
            canvas.drawLine(10, 18, 14, 18, paint);
        } else if (kind == Kind.HISTORY) {
            canvas.drawCircle(12, 12, 8.5f, paint);
            canvas.drawLine(12, 7, 12, 12, paint);
            canvas.drawLine(12, 12, 15.5f, 14, paint);
        } else if (kind == Kind.DOWNLOAD) {
            canvas.drawLine(12, 4, 12, 15, paint);
            canvas.drawLine(8, 11, 12, 15, paint);
            canvas.drawLine(12, 15, 16, 11, paint);
            Path tray = new Path();
            tray.moveTo(4, 15);
            tray.lineTo(4, 20);
            tray.lineTo(20, 20);
            tray.lineTo(20, 15);
            canvas.drawPath(tray, paint);
        } else if (kind == Kind.SAVED_OFFLINE) {
            canvas.drawCircle(12, 12, 8.5f, paint);
            canvas.drawLine(8, 12, 11, 15, paint);
            canvas.drawLine(11, 15, 16, 9.5f, paint);
        } else if (kind == Kind.NETWORK) {
            canvas.drawCircle(12, 12, 8.5f, paint);
            canvas.drawOval(8.5f, 3.5f, 15.5f, 20.5f, paint);
            canvas.drawLine(3.5f, 12, 20.5f, 12, paint);
        } else if (kind == Kind.DEVICE) {
            canvas.drawRoundRect(6, 3, 18, 21, 2, 2, paint);
            canvas.drawLine(9, 12, 11, 14, paint);
            canvas.drawLine(11, 14, 15, 10, paint);
            canvas.drawPoint(12, 18, paint);
        } else if (kind == Kind.CLOSE) {
            canvas.drawLine(6, 6, 18, 18, paint);
            canvas.drawLine(18, 6, 6, 18, paint);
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

    @Override public int getIntrinsicWidth() {
        return 24;
    }

    @Override public int getIntrinsicHeight() {
        return 24;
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
