package org.libjuice.test;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.hardware.Camera;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Gravity;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.TextView;
import android.widget.Toast;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.BinaryBitmap;
import com.google.zxing.DecodeHintType;
import com.google.zxing.MultiFormatReader;
import com.google.zxing.PlanarYUVLuminanceSource;
import com.google.zxing.Result;
import com.google.zxing.common.HybridBinarizer;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;

/**
 * 用后置摄像头扫二维码（Camera1 + ZXing），结果通过 intent extra "text" 返回。
 * 只支持横竖屏都无所谓的 QR 码；解码在单独线程做，预览帧丢帧不排队。
 */
public class QrScanActivity extends Activity implements SurfaceHolder.Callback {
    private static final String TAG = "JuiceNatTest";
    private static final int REQ_PERM = 1;

    private SurfaceView surfaceView;
    private SurfaceHolder holder;
    private Camera camera;
    private int previewW, previewH;
    private volatile boolean done;
    private Thread decodeThread;
    private final BlockingQueue<Object[]> frames = new ArrayBlockingQueue<Object[]>(1);
    private final Handler main = new Handler(Looper.getMainLooper());
    private MultiFormatReader reader;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        FrameLayout root = new FrameLayout(this);
        surfaceView = new SurfaceView(this);
        surfaceView.getHolder().addCallback(this);
        root.addView(surfaceView, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        TextView hint = new TextView(this);
        hint.setText("把另一台手机的二维码对准取景框（保持屏幕亮）");
        hint.setTextColor(Color.WHITE);
        hint.setBackgroundColor(0x88000000);
        hint.setGravity(Gravity.CENTER);
        hint.setPadding(20, 20, 20, 20);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM);
        root.addView(hint, lp);
        setContentView(root);

        Map<DecodeHintType, Object> hints = new EnumMap<DecodeHintType, Object>(DecodeHintType.class);
        hints.put(DecodeHintType.TRY_HARDER, Boolean.TRUE);
        List<BarcodeFormat> formats = new ArrayList<BarcodeFormat>();
        formats.add(BarcodeFormat.QR_CODE);
        hints.put(DecodeHintType.POSSIBLE_FORMATS, formats);
        reader = new MultiFormatReader();
        reader.setHints(hints);

        decodeThread = new Thread(new Runnable() {
            @Override
            public void run() {
                while (!done) {
                    try {
                        Object[] f = frames.take();
                        if (done || f[0] == null) {
                            break;
                        }
                        byte[] data = (byte[]) f[0];
                        int w = (Integer) f[1];
                        int h = (Integer) f[2];
                        PlanarYUVLuminanceSource src = new PlanarYUVLuminanceSource(data, w, h, 0, 0, w, h, false);
                        BinaryBitmap bb = new BinaryBitmap(new HybridBinarizer(src));
                        Result r;
                        try {
                            r = reader.decodeWithState(bb);
                        } catch (Throwable t) {
                            r = null;
                        }
                        if (r != null) {
                            final String text = r.getText();
                            main.post(new Runnable() {
                                @Override
                                public void run() {
                                    finishWith(text);
                                }
                            });
                            break;
                        }
                    } catch (InterruptedException e) {
                        break;
                    }
                }
            }
        }, "qr-decode");
        decodeThread.start();
    }

    private boolean hasPermission() {
        if (Build.VERSION.SDK_INT < 23) {
            return true;
        }
        return checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED;
    }

    @Override
    public void surfaceCreated(SurfaceHolder h) {
        holder = h;
        if (hasPermission()) {
            openCamera();
        } else if (Build.VERSION.SDK_INT >= 23) {
            requestPermissions(new String[]{Manifest.permission.CAMERA}, REQ_PERM);
        }
    }

    @Override
    public void surfaceChanged(SurfaceHolder h, int format, int width, int height) {
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder h) {
        releaseCamera();
        holder = null;
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        if (requestCode == REQ_PERM && grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            if (holder != null) {
                openCamera();
            }
        } else {
            Toast.makeText(this, "没有相机权限，无法扫码", Toast.LENGTH_SHORT).show();
            finish();
        }
    }

    private void openCamera() {
        if (camera != null || holder == null || done) {
            return;
        }
        try {
            camera = Camera.open();
            Camera.Parameters p = camera.getParameters();
            List<Camera.Size> sizes = p.getSupportedPreviewSizes();
            Camera.Size best = null;
            long bestDiff = Long.MAX_VALUE;
            for (Camera.Size s : sizes) {
                long diff = Math.abs((long) s.width * s.height - 1280L * 720L);
                if (diff < bestDiff) {
                    bestDiff = diff;
                    best = s;
                }
            }
            if (best != null) {
                p.setPreviewSize(best.width, best.height);
                previewW = best.width;
                previewH = best.height;
            }
            List<String> focusModes = p.getSupportedFocusModes();
            if (focusModes != null && focusModes.contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO)) {
                p.setFocusMode(Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO);
            }
            p.setPreviewFormat(android.graphics.ImageFormat.NV21);
            camera.setParameters(p);
            camera.setDisplayOrientation(90);
            camera.setPreviewDisplay(holder);
            camera.setPreviewCallback(new Camera.PreviewCallback() {
                @Override
                public void onPreviewFrame(byte[] data, Camera cam) {
                    if (done || data == null) {
                        return;
                    }
                    if (!frames.isEmpty()) {
                        return; // 上一帧还没解完
                    }
                    frames.offer(new Object[]{data.clone(), previewW, previewH});
                }
            });
            camera.startPreview();
        } catch (Throwable t) {
            Log.e(TAG, "open camera failed", t);
            Toast.makeText(this, "打开相机失败: " + t, Toast.LENGTH_LONG).show();
            releaseCamera();
            finish();
        }
    }

    private void releaseCamera() {
        Camera c = camera;
        camera = null;
        if (c != null) {
            try {
                c.setPreviewCallback(null);
                c.stopPreview();
            } catch (Throwable ignore) {
            }
            try {
                c.release();
            } catch (Throwable ignore) {
            }
        }
    }

    private void finishWith(String text) {
        if (done) {
            return;
        }
        done = true;
        Intent it = new Intent();
        it.putExtra("text", text);
        setResult(RESULT_OK, it);
        finish();
    }

    @Override
    protected void onDestroy() {
        done = true;
        releaseCamera();
        frames.offer(new Object[]{null, 0, 0});
        if (decodeThread != null) {
            decodeThread.interrupt();
        }
        super.onDestroy();
    }
}
