package com.codelphi.airplay;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.util.AttributeSet;
import android.view.View;

/** A decorative diagram of a phone wirelessly sharing its screen with a TV. */
public final class CastIllustrationView extends View {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

    public CastIllustrationView(Context context, AttributeSet attributes) {
        super(context, attributes);
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float scale = Math.min(getWidth() / 340f, getHeight() / 174f);
        canvas.save();
        canvas.translate((getWidth() - 340 * scale) / 2, (getHeight() - 174 * scale) / 2);
        canvas.scale(scale, scale);

        paint.setShader(new RadialGradient(204, 78, 133, new int[]{0x3555C8E2, 0x0055C8E2},
                null, Shader.TileMode.CLAMP));
        canvas.drawCircle(204, 78, 133, paint);
        paint.setShader(null);

        rounded(canvas, 121, 14, 320, 142, 10, 0xFF101E2E);
        outline(canvas, 121, 14, 320, 142, 10, 0xFF8CB9D0, 1.8f);
        screen(canvas, 128, 21, 313, 135, 5);
        line(canvas, 220, 143, 220, 157, 0xFF8CB9D0, 2);
        line(canvas, 190, 158, 250, 158, 0xFF8CB9D0, 2);

        rounded(canvas, 26, 49, 88, 161, 10, 0xFF102234);
        outline(canvas, 26, 49, 88, 161, 10, 0xFFB6D6E5, 2);
        screen(canvas, 31, 55, 83, 155, 6);
        rounded(canvas, 47, 58, 67, 61, 1.5f, 0xFF26394B);

        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(2.4f);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setColor(0xFF9DEEF4);
        canvas.drawArc(new RectF(61, 62, 119, 120), -50, 100, false, paint);
        canvas.drawArc(new RectF(68, 69, 112, 113), -50, 100, false, paint);
        canvas.drawArc(new RectF(75, 76, 105, 106), -50, 100, false, paint);
        paint.setStyle(Paint.Style.FILL);
        canvas.drawCircle(96, 91, 2.5f, paint);
        canvas.restore();
    }

    private void screen(Canvas canvas, float left, float top, float right, float bottom, float radius) {
        RectF rect = new RectF(left, top, right, bottom);
        Path clip = new Path();
        clip.addRoundRect(rect, radius, radius, Path.Direction.CW);
        canvas.save();
        canvas.clipPath(clip);
        paint.setShader(new LinearGradient(left, top, right, bottom,
                new int[]{0xFF214567, 0xFF28596F, 0xFF111D35}, null, Shader.TileMode.CLAMP));
        canvas.drawRect(rect, paint);
        paint.setShader(null);
        float width = rect.width(), height = rect.height();
        Path wave = new Path();
        wave.moveTo(left, top + height * .72f);
        wave.cubicTo(left + width * .38f, top + height * .24f,
                left + width * .65f, top + height * .9f, right, top + height * .18f);
        wave.lineTo(right, bottom);
        wave.lineTo(left, bottom);
        wave.close();
        paint.setShader(new LinearGradient(left, top, right, bottom, 0xFFB3E2DF, 0xFF397F9E, Shader.TileMode.CLAMP));
        canvas.drawPath(wave, paint);
        paint.setShader(null);
        canvas.restore();
    }

    private void rounded(Canvas canvas, float left, float top, float right, float bottom, float radius, int color) {
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(color);
        canvas.drawRoundRect(left, top, right, bottom, radius, radius, paint);
    }

    private void outline(Canvas canvas, float left, float top, float right, float bottom, float radius, int color, float width) {
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(width);
        paint.setColor(color);
        canvas.drawRoundRect(left, top, right, bottom, radius, radius, paint);
        paint.setStyle(Paint.Style.FILL);
    }

    private void line(Canvas canvas, float x1, float y1, float x2, float y2, int color, float width) {
        paint.setStrokeWidth(width);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setColor(color);
        canvas.drawLine(x1, y1, x2, y2, paint);
    }
}
