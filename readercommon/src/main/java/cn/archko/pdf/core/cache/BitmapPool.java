package cn.archko.pdf.core.cache;

import android.graphics.Bitmap;
import android.graphics.Color;

import androidx.annotation.NonNull;

import java.util.ArrayList;
import java.util.List;

/**
 * Created by archko on 16/12/24.
 */
public class BitmapPool {

    // 池子同时受数量和总字节数限制，避免大图缩放产生的大尺寸位图长期占住内存。
    private static final int MAX_POOL_COUNT = 12;
    private static final long MAX_POOL_BYTES = 24L * 1024L * 1024L;
    private static final long MAX_SINGLE_BITMAP_BYTES = 10L * 1024L * 1024L;

    private final List<Bitmap> pooled = new ArrayList<>(MAX_POOL_COUNT);
    private long pooledBytes = 0L;
    private final Object mLock = new Object();

    public static BitmapPool getInstance() {
        return BitmapPool.Factory.instance;
    }

    private static final class Factory {

        private static final BitmapPool instance = new BitmapPool();
    }

    private BitmapPool() {
    }

    public Bitmap acquire(int width, int height) {
        return acquire(width, height, Bitmap.Config.ARGB_8888);
    }

    public Bitmap acquire(int width, int height, Bitmap.Config config) {
        if (width <= 0 || height <= 0) {
            throw new IllegalArgumentException("width and height must be > 0");
        }
        final Bitmap.Config finalConfig = (config == null) ? Bitmap.Config.ARGB_8888 : config;

        synchronized (mLock) {
            // 从最近放入的位图开始查找尺寸/配置完全匹配的项，避免队头尺寸不匹配就放弃整个池。
            for (int i = pooled.size() - 1; i >= 0; i--) {
                Bitmap candidate = pooled.get(i);
                long candidateBytes = byteSize(candidate);
                if (candidate.isRecycled()) {
                    pooled.remove(i);
                    pooledBytes = Math.max(0L, pooledBytes - candidateBytes);
                    continue;
                }
                if (candidate.getConfig() != finalConfig) {
                    pooled.remove(i);
                    pooledBytes = Math.max(0L, pooledBytes - candidateBytes);
                    recycle(candidate);
                    continue;
                }
                if (candidate.getWidth() == width && candidate.getHeight() == height) {
                    try {
                        // 擦除颜色（0表示透明），复用前清空画布
                        candidate.eraseColor(0);
                        pooled.remove(i);
                        pooledBytes = Math.max(0L, pooledBytes - candidateBytes);
                        return candidate;
                    } catch (Exception e) {
                        // 极端情况擦除失败，回收后继续查找
                        pooled.remove(i);
                        pooledBytes = Math.max(0L, pooledBytes - candidateBytes);
                        recycle(candidate);
                    }
                }
            }
        }

        // 池内无可用Bitmap，新建
        return createBitmapSafe(width, height, finalConfig);
    }

    public void release(Bitmap bitmap) {
        if (bitmap == null || bitmap.isRecycled() || !bitmap.isMutable()) {
            return;
        }
        final long bytes = byteSize(bitmap);
        if (bytes <= 0L || bytes > MAX_SINGLE_BITMAP_BYTES) {
            // 超大位图不进入池子，否则一次缩放就可能把几十 MB 内存留在池中
            recycle(bitmap);
            return;
        }

        synchronized (mLock) {
            for (Bitmap item : pooled) {
                if (item == bitmap) {
                    return;
                }
            }
            // 超出数量或总内存预算时，优先淘汰池中最早放入的位图
            while (!pooled.isEmpty()
                    && (pooled.size() >= MAX_POOL_COUNT || pooledBytes + bytes > MAX_POOL_BYTES)) {
                Bitmap removed = pooled.remove(0);
                pooledBytes = Math.max(0L, pooledBytes - byteSize(removed));
                if (removed != bitmap) {
                    recycle(removed);
                }
            }
            if (pooled.size() < MAX_POOL_COUNT && pooledBytes + bytes <= MAX_POOL_BYTES) {
                pooled.add(bitmap);
                pooledBytes += bytes;
            } else {
                recycle(bitmap);
            }
        }
    }

    public void clear() {
        synchronized (mLock) {
            for (Bitmap bitmap : pooled) {
                recycle(bitmap);
            }
            pooled.clear();
            pooledBytes = 0L;
        }
    }

    private Bitmap createBitmapSafe(int width, int height, @NonNull Bitmap.Config config) {
        try {
            return Bitmap.createBitmap(width, height, config);
        } catch (OutOfMemoryError | IllegalArgumentException e) {
            // OOM 时先释放池内缓存，再按原配置重试一次
            clear();
            try {
                return Bitmap.createBitmap(width, height, config);
            } catch (OutOfMemoryError | IllegalArgumentException retryError) {
                // 内存仍然不足时，降级为 RGB_565（更省内存）
                try {
                    Bitmap fallback = Bitmap.createBitmap(width, height, Bitmap.Config.RGB_565);
                    // RGB_565 没有 alpha，未绘制区域默认是黑色，需涂白避免页面发黑
                    fallback.eraseColor(Color.WHITE);
                    return fallback;
                } catch (OutOfMemoryError | IllegalArgumentException ex) {
                    throw new RuntimeException(
                            "create bitmap failed, width:" + width + ", height:" + height,
                            ex
                    );
                }
            }
        }
    }

    private static long byteSize(Bitmap bitmap) {
        if (bitmap == null || bitmap.isRecycled()) {
            return 0L;
        }
        try {
            return bitmap.getAllocationByteCount();
        } catch (Throwable ignored) {
            try {
                return bitmap.getByteCount();
            } catch (Throwable t) {
                return 0L;
            }
        }
    }

    private static void recycle(Bitmap bitmap) {
        if (bitmap == null) {
            return;
        }
        try {
            if (!bitmap.isRecycled()) {
                bitmap.recycle();
            }
        } catch (Exception ignored) {
            // 忽略回收异常，保证清理流程完成
        }
    }
}
