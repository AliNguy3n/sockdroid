package net.typeblog.socks;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.util.AttributeSet;
import android.widget.Switch;

public class iOSSwitch extends Switch {
    private Paint textPaint;
    private String onText = "ON";
    private String offText = "OFF";

    public iOSSwitch(Context context) {
        super(context);
        init();
    }

    public iOSSwitch(Context context, AttributeSet attrs) {
        super(context, attrs);
        init();
    }

    public iOSSwitch(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        init();
    }

    private void init() {
        textPaint = new Paint();
        textPaint.setAntiAlias(true);
        textPaint.setTextSize(12 * getResources().getDisplayMetrics().density);
        textPaint.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
    }

    public void setOnText(String text) {
        this.onText = text;
        invalidate();
    }

    public void setOffText(String text) {
        this.offText = text;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);

        String text = isChecked() ? onText : offText;
        textPaint.setTextAlign(isChecked() ? Paint.Align.RIGHT : Paint.Align.LEFT);
        textPaint.setColor(isChecked() ? Color.WHITE : Color.DKGRAY);

        float x = getWidth() / 2f;
        float y = getHeight() / 2f - (textPaint.descent() + textPaint.ascent()) / 2f;

        canvas.drawText(text, x, y, textPaint);
    }
}

