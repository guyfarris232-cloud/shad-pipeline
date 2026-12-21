package com.longshot;
import android.accessibilityservice.*;
import android.app.AlertDialog;
import android.content.ContentValues;
import android.content.Context;
import android.graphics.*;
import android.net.Uri;
import android.os.*;
import android.provider.MediaStore;
import android.view.*;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.*;
import java.io.*;
import java.util.*;

public class ShotService extends AccessibilityService {
  static final int QUALITY = 30, OUT_WIDTH = 720;
  int misses;
  String target = "";
  final Handler h = new Handler(Looper.getMainLooper());
  final List<byte[]> parts = new ArrayList<>();
  final List<Integer> heights = new ArrayList<>();
  String group;
  TextView button;
  boolean running, stop;
  Bitmap prev;
  int[][] prevRows;
  int top, bottom, total;

  protected void onServiceConnected() {
    button = new TextView(this);
    button.setText("●");
    button.setTextSize(26);
    button.setTextColor(Color.WHITE);
    button.setGravity(Gravity.CENTER);
    button.setBackgroundColor(0xCCD32F2F);
    button.setContentDescription("Take long screenshot");
    button.setOnClickListener(v -> { if (running) stop = true; else start(); });
    button.setOnLongClickListener(v -> { if (!running) disableSelf(); return true; });
    int size = (int) (56 * getResources().getDisplayMetrics().density);
    WindowManager.LayoutParams p = new WindowManager.LayoutParams(size, size,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
            | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON, PixelFormat.TRANSLUCENT);
    p.gravity = Gravity.END | Gravity.CENTER_VERTICAL;
    getSystemService(WindowManager.class).addView(button, p);
  }

  void start() {
    running = true; stop = false;
    misses = 0;
    AccessibilityNodeInfo root = getRootInActiveWindow();
    target = root == null ? "" : String.valueOf(root.getPackageName());
    group = groupName(); heights.clear();
    parts.clear(); prev = null; prevRows = null; total = 0;
    button.setText("■");
    button.setContentDescription("Stop capture");
    h.postDelayed(() -> capture(0), 300);
  }

  boolean away() {
    AccessibilityNodeInfo root = getRootInActiveWindow();
    return root != null && !target.isEmpty() && !target.equals(String.valueOf(root.getPackageName()));
  }

  void capture(int tries) {
    if (stop) { finishShot(null); return; }
    if (away()) { h.postDelayed(() -> capture(0), 1000); return; }
    button.setVisibility(View.INVISIBLE);
    h.postDelayed(() -> takeScreenshot(Display.DEFAULT_DISPLAY, getMainExecutor(),
        new TakeScreenshotCallback() {
          public void onSuccess(ScreenshotResult r) {
            Bitmap hw = Bitmap.wrapHardwareBuffer(r.getHardwareBuffer(), r.getColorSpace());
            Bitmap b = hw.copy(Bitmap.Config.ARGB_8888, false);
            hw.recycle();
            r.getHardwareBuffer().close();
            button.setVisibility(View.VISIBLE);
            new Thread(() -> process(b)).start();
          }
          public void onFailure(int code) {
            button.setVisibility(View.VISIBLE);
            h.postDelayed(() -> capture(0), 1000);
          }
        }), 150);
  }

  void process(Bitmap b) {
    int[][] rows = rows(b);
    if (prev == null) { prev = b; prevRows = rows; h.post(this::scroll); return; }
    if (b.getWidth() != prev.getWidth() || b.getHeight() != prev.getHeight()) {
      h.postDelayed(() -> capture(0), 1500); return; // wait for the old rotation
    }
    int height = b.getHeight();
    if (parts.isEmpty()) {
      int id = getResources().getIdentifier("status_bar_height", "dimen", "android");
      top = id > 0 ? getResources().getDimensionPixelSize(id) : 0;
      while (top < height / 4 && diff(prevRows[top], rows[top]) < 3) top++;
      bottom = height;
      while (bottom > height * 3 / 4 && diff(prevRows[bottom - 1], rows[bottom - 1]) < 3) bottom--;
    }
    if (score(prevRows, rows, 0) < 0.4) { // end only after 3 unmoved frames
      h.postDelayed(this::scroll, 500); return; // not moved: keep trying
    }
    int body = bottom - top, best = 0;
    double bestScore = 1e9, bestRaw = 1e9;
    for (int d = 1; d < body * 4 / 5; d++) {
      double raw = score(prevRows, rows, d);
      // Tie-breaker for blank or repeating areas: prefer the swipe distance
      double s = raw + Math.abs(d - height * 0.4) * 0.0005;
      if (s < bestScore) { bestScore = s; bestRaw = raw; best = d; }
    }
    if (bestRaw > 12) {
      if (++misses <= 5) { h.postDelayed(() -> capture(0), 1500); return; }
      best = Math.min((int) (height * 0.4f), body); // can't align: use swipe length, carry on
    }
    if (parts.isEmpty()) add(prev, 0, bottom);
    add(b, bottom - best, best);
    prev = b; prevRows = rows;
    misses = 0;
    h.post(() -> { scroll(); });
  }

  void add(Bitmap src, int y, int height) {
    Bitmap part = Bitmap.createBitmap(src.getWidth(), height, Bitmap.Config.RGB_565);
    new Canvas(part).drawBitmap(src, 0, -y, null);
    ByteArrayOutputStream os = new ByteArrayOutputStream();
    int w = Math.min(OUT_WIDTH, src.getWidth());
    int hh = Math.max(1, height * w / src.getWidth());
    Bitmap small = Bitmap.createScaledBitmap(part, w, hh, true);
    small.compress(Bitmap.CompressFormat.JPEG, QUALITY, os);
    if (small != part) small.recycle();
    part.recycle();
    parts.add(os.toByteArray());
    heights.add(hh);
    total += hh;
  }

  // Chat title = longest text in the header band that isn't a member count
  String groupName() {
    AccessibilityNodeInfo root = getRootInActiveWindow();
    if (root == null) return "";
    int limit = getResources().getDisplayMetrics().heightPixels * 12 / 100;
    String best = "";
    ArrayDeque<AccessibilityNodeInfo> queue = new ArrayDeque<>();
    queue.add(root);
    while (!queue.isEmpty()) {
      AccessibilityNodeInfo n = queue.poll();
      for (int i = 0; i < n.getChildCount(); i++) {
        AccessibilityNodeInfo c = n.getChild(i);
        if (c != null) queue.add(c);
      }
      CharSequence cs = n.getText() != null ? n.getText() : n.getContentDescription();
      Rect r = new Rect();
      n.getBoundsInScreen(r);
      if (cs == null || !n.isVisibleToUser() || r.bottom > limit) continue;
      for (String line : cs.toString().split("\\n")) {
        line = line.trim();
        if (line.length() > 3 && line.length() > best.length() && !line.contains("عضو")
            && !line.contains("آنلاین") && !line.contains("اتصال")) best = line;
      }
    }
    return best;
  }

  int[][] rows(Bitmap b) {
    int w = b.getWidth(), n = w * 92 / 100 / 8; // skips the scrollbar edge
    int[][] out = new int[b.getHeight()][n];
    int[] line = new int[w];
    for (int y = 0; y < out.length; y++) {
      b.getPixels(line, 0, w, 0, y, w, 1);
      for (int i = 0; i < n; i++) out[y][i] = (line[i * 8] >> 8) & 255;
    }
    return out;
  }

  double diff(int[] a, int[] b) {
    long sum = 0;
    for (int i = 0; i < a.length; i += 2) sum += Math.abs(a[i] - b[i]);
    return sum / (double) ((a.length + 1) / 2);
  }

  double score(int[][] a, int[][] b, int d) {
    double sum = 0;
    int count = 0;
    for (int y = top; y + d < bottom; y += 3, count++) sum += diff(a[y + d], b[y]);
    return sum / Math.max(1, count);
  }

  void scroll() {
    if (stop) { finishShot(null); return; }
    if (away()) { h.postDelayed(this::scroll, 1000); return; }
    float x = prev.getWidth() / 2f, from = prev.getHeight() * 0.7f, to = prev.getHeight() * 0.3f;
    Path move = new Path(); move.moveTo(x, from); move.lineTo(x, to);
    Path hold = new Path(); hold.moveTo(x, to); hold.lineTo(x, to + 1);
    GestureDescription.StrokeDescription first =
        new GestureDescription.StrokeDescription(move, 0, 600, true);
    send(first, () -> send(first.continueStroke(hold, 0, 250, false),
        () -> h.postDelayed(() -> capture(0), 700))); // hold prevents a fling
  }

  void send(GestureDescription.StrokeDescription s, Runnable next) {
    boolean ok = dispatchGesture(new GestureDescription.Builder().addStroke(s).build(),
        new GestureResultCallback() {
          public void onCompleted(GestureDescription g) { next.run(); }
          public void onCancelled(GestureDescription g) { retry(); }
        }, null);
    if (!ok) retry();
  }

  void retry() {
    h.postDelayed(() -> capture(0), 1500);
  }

  void finishShot(String warning) {
    button.setVisibility(View.VISIBLE);
    if (warning != null) toast(warning);
    if (prev == null) { reset(); return; }
    button.setText("…");
    new Thread(() -> {
      try {
        if (parts.isEmpty()) add(prev, 0, prev.getHeight());
        else if (bottom < prev.getHeight()) add(prev, bottom, prev.getHeight() - bottom);
        h.post(this::nameAndSave);
      } catch (Exception | OutOfMemoryError e) {
        h.post(() -> { toast("Failed: " + e); reset(); });
      }
    }).start();
  }

  // Asks for the name only if the header could not be read
  void nameAndSave() {
    if (!group.isEmpty()) { save(group); return; }
    String fallback = "shad_" + System.currentTimeMillis();
    Context themed = new ContextThemeWrapper(this, android.R.style.Theme_DeviceDefault_Dialog);
    EditText input = new EditText(themed);
    input.setHint("Group name");
    AlertDialog d = new AlertDialog.Builder(themed)
        .setTitle("Name this PDF").setView(input).setCancelable(false)
        .setPositiveButton("Save", (x, w) -> {
          String s = input.getText().toString().trim();
          save(s.isEmpty() ? fallback : s);
        }).create();
    d.getWindow().setType(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY);
    d.show();
  }

  void save(String name) {
    int width = Math.min(OUT_WIDTH, prev.getWidth());
    String clean = name.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", " ").trim();
    String file = clean.substring(0, Math.min(clean.length(), 60)) + ".pdf";
    new Thread(() -> {
      String msg = "Saved: Download/Shad/" + file;
      try {
        ContentValues v = new ContentValues();
        v.put(MediaStore.Downloads.DISPLAY_NAME, file);
        v.put(MediaStore.Downloads.MIME_TYPE, "application/pdf");
        v.put(MediaStore.Downloads.RELATIVE_PATH, "Download/Shad");
        Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
        try (OutputStream os = getContentResolver().openOutputStream(uri)) { writePdf(os, width); }
      } catch (Exception e) { msg = "Save failed: " + e; }
      String m = msg;
      h.post(() -> { toast(m); reset(); });
    }).start();
  }

  // One continuous page, one JPEG per slice (same layout as LongPDF)
  void writePdf(OutputStream os, int width) throws IOException {
    int n = parts.size();
    double s = Math.min(1.0, 14400.0 / Math.max(width, total));
    double w = width * s, height = total * s;
    ByteArrayOutputStream pdf = new ByteArrayOutputStream();
    int[] off = new int[5 + n];
    put(pdf, "%PDF-1.4\n");
    off[1] = pdf.size(); put(pdf, "1 0 obj\n<< /Type /Catalog /Pages 2 0 R >>\nendobj\n");
    off[2] = pdf.size(); put(pdf, "2 0 obj\n<< /Type /Pages /Kids [3 0 R] /Count 1 >>\nendobj\n");
    StringBuilder images = new StringBuilder(), content = new StringBuilder();
    double y = height;
    for (int i = 0; i < n; i++) {
      double hh = heights.get(i) * s;
      y -= hh;
      images.append("/Im" + i + " " + (5 + i) + " 0 R ");
      content.append(String.format(Locale.US, "q %.3f 0 0 %.3f 0 %.3f cm /Im%d Do Q\n", w, hh, y, i));
    }
    off[3] = pdf.size();
    put(pdf, String.format(Locale.US, "3 0 obj\n<< /Type /Page /Parent 2 0 R /MediaBox [0 0 %.3f %.3f] ", w, height)
        + "/Resources << /XObject << " + images + ">> >> /Contents 4 0 R >>\nendobj\n");
    off[4] = pdf.size();
    put(pdf, "4 0 obj\n<< /Length " + content.length() + " >>\nstream\n" + content + "endstream\nendobj\n");
    for (int i = 0; i < n; i++) {
      off[5 + i] = pdf.size();
      put(pdf, (5 + i) + " 0 obj\n<< /Type /XObject /Subtype /Image /Width " + width + " /Height " + heights.get(i)
          + " /ColorSpace /DeviceRGB /BitsPerComponent 8 /Filter /DCTDecode /Length " + parts.get(i).length + " >>\nstream\n");
      pdf.write(parts.get(i));
      put(pdf, "\nendstream\nendobj\n");
    }
    int xref = pdf.size();
    put(pdf, "xref\n0 " + (5 + n) + "\n0000000000 65535 f \n");
    for (int i = 1; i < 5 + n; i++) put(pdf, String.format(Locale.US, "%010d 00000 n \n", off[i]));
    put(pdf, "trailer\n<< /Size " + (5 + n) + " /Root 1 0 R >>\nstartxref\n" + xref + "\n%%EOF\n");
    pdf.writeTo(os);
  }

  void put(ByteArrayOutputStream o, String s) throws IOException {
    o.write(s.getBytes("ISO-8859-1"));
  }

  void reset() {
    running = false; parts.clear(); prev = null; prevRows = null;
    button.setText("●");
    button.setContentDescription("Take long screenshot");
  }

  void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_LONG).show(); }
  public void onAccessibilityEvent(AccessibilityEvent e) {}
  public void onInterrupt() {} // notifications must not stop a capture
  public void onDestroy() {
    h.removeCallbacksAndMessages(null);
    if (button != null) getSystemService(WindowManager.class).removeView(button);
    super.onDestroy();
  }
}
