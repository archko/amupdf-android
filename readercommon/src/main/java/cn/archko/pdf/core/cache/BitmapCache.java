package cn.archko.pdf.core.cache;

import android.graphics.Bitmap;

import java.util.LinkedHashMap;
import java.util.Map;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

/**
 * @author: archko 2019/12/25 :15:54
 */
public class BitmapCache {

    public static BitmapCache getInstance() {
        return Factory.instance;
    }

    private static final class Factory {

        private static final BitmapCache instance = new BitmapCache();
    }

    private BitmapCache() {
        pageCache = new InnerCache(MAX_PAGE_SIZE_IN_BYTES);
        nodeCache = new InnerCache(MAX_NODE_SIZE_IN_BYTES);
    }

    public static void setMaxMemory(float maxMemory) {
        MAX_PAGE_SIZE_IN_BYTES = (int) (maxMemory * 0.3);
        MAX_NODE_SIZE_IN_BYTES = (int) (maxMemory - MAX_PAGE_SIZE_IN_BYTES);
        BitmapCache cache = Factory.instance;
        cache.pageCache.setMaxByte(MAX_PAGE_SIZE_IN_BYTES);
        cache.nodeCache.setMaxByte(MAX_NODE_SIZE_IN_BYTES);
    }

    private InnerCache pageCache;
    private InnerCache nodeCache;

    public final Bitmap getBitmap(@NonNull String key) {
        return pageCache.getBitmap(key);
    }

    @Nullable
    public final Bitmap addBitmap(@NonNull String key, @NonNull Bitmap value) {
        return pageCache.addBitmap(key, value);
    }

    public final Bitmap remove(@NonNull String key) {
        return pageCache.remove(key);
    }

    public final Bitmap getNodeBitmap(@NonNull String key) {
        return nodeCache.getBitmap(key);
    }

    @Nullable
    public final Bitmap addNodeBitmap(@NonNull String key, @NonNull Bitmap value) {
        return nodeCache.addBitmap(key, value);
    }

    public final Bitmap removeNode(@NonNull String key) {
        return nodeCache.remove(key);
    }

    public final void clear() {
        pageCache.clear();
        nodeCache.clear();
    }

    public final void clearNode() {
        nodeCache.clear();
    }

    /**
     * 页面缩略图的缓存大小,通常按页面高宽的1/4,如果页面非常大,比如4000,那么缓存能存10多屏
     */
    private static int MAX_PAGE_SIZE_IN_BYTES = 64 * 1024 * 1024;
    /**
     * 节点的缓存,平均一个1080*2240的屏幕上的node需要2419200*4,大约8mb多点,32m可以缓存几个屏幕
     */
    private static int MAX_NODE_SIZE_IN_BYTES = 64 * 1024 * 1024;

    private static class InnerCache {
        private int maxByte = MAX_PAGE_SIZE_IN_BYTES;
        private int mPoolSizeInBytes = 0;

        private final LinkedHashMap<String, Bitmap> bitmapLinkedMap = new LinkedHashMap<>(16, 0.75f, true);

        private int putCount;
        private int createCount;
        private int evictionCount;
        private int hitCount;
        private int missCount;

        public InnerCache(int maxByte) {
            this.maxByte = maxByte;
        }

        public void setMaxByte(int maxByte) {
            synchronized (this) {
                this.maxByte = maxByte;
                while (!bitmapLinkedMap.isEmpty() && mPoolSizeInBytes > maxByte) {
                    removeLast();
                }
            }
        }

        @Nullable
        public final Bitmap getBitmap(@NonNull String key) {
            if (key == null) {
                throw new NullPointerException("key == null");
            }

            Bitmap mapValue;
            synchronized (this) {
                mapValue = bitmapLinkedMap.get(key);
                if (mapValue != null) {
                    if (mapValue.isRecycled()) {
                        bitmapLinkedMap.remove(key);
                        caculateSize();
                        return null;
                    }
                    hitCount++;
                    return mapValue;
                }
                missCount++;
            }
            return null;
        }

        @Nullable
        public final Bitmap addBitmap(@NonNull String key, @NonNull Bitmap value) {
            if (key == null || value == null) {
                throw new NullPointerException("key == null || value == null");
            }
            if (value.isRecycled()) {
                return null;
            }

            Bitmap previous;
            synchronized (this) {
                int valueBytes = value.getByteCount();
                while (!bitmapLinkedMap.isEmpty() && mPoolSizeInBytes + valueBytes > maxByte) {
                    removeLast();
                }

                mPoolSizeInBytes += valueBytes;

                putCount++;
                previous = bitmapLinkedMap.put(key, value);
                if (previous != null && !previous.isRecycled()) {
                    mPoolSizeInBytes -= previous.getByteCount();
                }
            }
            //System.out.println(String.format("put.size:%s, key:%s, val:%s, size:%s", map.size(), key, value, mPoolSizeInBytes));

            if (previous != null) {
                entryRemoved(false, key, previous, value);
            }

            return previous;
        }

        private void removeLast() {
            String key;
            Bitmap value;
            synchronized (this) {
                if (bitmapLinkedMap.isEmpty()) {
                    return;
                }

                Map.Entry<String, Bitmap> toEvict = bitmapLinkedMap.entrySet().iterator().next();
                key = toEvict.getKey();
                value = toEvict.getValue();
                bitmapLinkedMap.remove(key);
                if (!value.isRecycled()) {
                    mPoolSizeInBytes -= value.getByteCount();
                } else {
                    caculateSize();
                }

                evictionCount++;
            }
            //System.out.println(String.format("removeLast.size:%s, key:%s,val:%s, size:%s", map.size(), key, value, mPoolSizeInBytes));

            entryRemoved(true, key, value, null);
        }

        private void caculateSize() {
            int size = 0;
            int oldSize = mPoolSizeInBytes;
            for (Map.Entry<String, Bitmap> entry : bitmapLinkedMap.entrySet()) {
                if (!entry.getValue().isRecycled()) {
                    size += entry.getValue().getByteCount();
                }
            }
            mPoolSizeInBytes = size;
            //System.out.println("caculateSize:" + size + " old:" + oldSize);
        }

        @Nullable
        public final Bitmap remove(@NonNull String key) {
            if (key == null) {
                throw new NullPointerException("key == null");
            }

            Bitmap previous;
            synchronized (this) {
                previous = bitmapLinkedMap.remove(key);
                if (previous != null) {
                    if (!previous.isRecycled()) {
                        mPoolSizeInBytes -= previous.getByteCount();
                    } else {
                        caculateSize();
                    }
                }
            }

            if (previous != null) {
                entryRemoved(false, key, previous, null);
            }

            return previous;
        }

        protected void entryRemoved(boolean evicted, @NonNull String key, @NonNull Bitmap oldValue,
                                    @Nullable Bitmap newValue) {
        }

        @Nullable
        protected Bitmap create(@NonNull String key) {
            return null;
        }

        public final void clear() {
            int size = bitmapLinkedMap.size();
            for (int i = 0; i < size; i++) {
                removeLast();
            }
        }

        public synchronized final int hitCount() {
            return hitCount;
        }

        public synchronized final int missCount() {
            return missCount;
        }

        public synchronized final int createCount() {
            return createCount;
        }

        public synchronized final int putCount() {
            return putCount;
        }

        public synchronized final int evictionCount() {
            return evictionCount;
        }

        public synchronized final Map<String, Bitmap> snapshot() {
            return new LinkedHashMap<String, Bitmap>(bitmapLinkedMap);
        }
    }
}
