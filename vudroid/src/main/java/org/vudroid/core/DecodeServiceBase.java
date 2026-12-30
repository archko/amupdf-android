package org.vudroid.core;

import android.graphics.Bitmap;
import android.graphics.Rect;
import android.graphics.RectF;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Message;
import android.text.TextUtils;
import android.util.Log;
import android.util.SparseArray;
import android.view.View;

import org.vudroid.core.codec.CodecContext;
import org.vudroid.core.codec.CodecDocument;
import org.vudroid.core.codec.CodecPage;
import org.vudroid.core.codec.OutlineLink;
import org.vudroid.djvudroid.codec.DjvuContext;
import org.vudroid.epub.codec.EpubContext;
import org.vudroid.epub.codec.EpubDocument;
import org.vudroid.pdfdroid.codec.PdfContext;

import java.io.IOException;
import java.lang.ref.SoftReference;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentHashMap;

import cn.archko.pdf.core.cache.BitmapCache;
import cn.archko.pdf.core.cache.BitmapPool;
import cn.archko.pdf.core.cache.FetcherCache;
import cn.archko.pdf.core.common.APageSizeLoader;
import cn.archko.pdf.core.common.IntentFile;
import cn.archko.pdf.core.common.Logcat;
import cn.archko.pdf.core.entity.APage;
import cn.archko.pdf.core.entity.CropMode;
import cn.archko.pdf.core.entity.ReflowBean;
import cn.archko.pdf.core.entity.ReflowStyle;
import cn.archko.pdf.core.utils.SmartCropUtils;

public class DecodeServiceBase implements DecodeService {
    private static final int PAGE_POOL_SIZE = 6;
    private static final int MSG_DECODE_START = 0;
    private static final int MSG_DECODE_SELECT = 1;
    private static final int MSG_DECODE_CANCEL = 2;
    private static final int MSG_DECODE_FINISH = 4;
    private static final int MSG_DECODE_TASK = 5;
    private CodecContext codecContext;

    private View containerView;
    private CodecDocument document;
    public static final String TAG = "DecodeService";
    private final HashMap<String, DecodeTask> nodeTasks = new HashMap<>(64, 0.75f);
    private final HashMap<String, DecodeTask> pageTasks = new HashMap<>(32, 0.75f);
    private final ConcurrentHashMap<String, DecodeTask> decodingTasks = new ConcurrentHashMap<>(2);
    private final List<DecodeTask> cropTasks = new ArrayList<>();
    private final SparseArray<SoftReference<CodecPage>> pages = new SparseArray<>();
    private final Queue<Integer> pageEvictionQueue = new LinkedList<>();
    private int oriention = DocumentView.VERTICAL;
    private boolean isRecycled;
    private Handler mHandler;
    private Handler mDecodeHandler;
    private volatile List<APage> aPageList = new ArrayList<>();
    private String path;
    private boolean cachePage = true;
    private int cropMode = CropMode.NONE;
    private volatile APageSizeLoader.PageSizeBean pageSizeBean;
    private final Object documentLock = new Object();
    private volatile int layoutVersion = 0;
    private final Handler.Callback mCallback = new Handler.Callback() {
        public boolean handleMessage(Message msg) {
            int what = msg.what;
            if (what == MSG_DECODE_START) {
                addDecodeTask(msg);
            } else if (what == MSG_DECODE_SELECT) {
                selectDecodeTask(msg);
            } else if (what == MSG_DECODE_CANCEL) {
                cancelDecodeTask(msg);
            }
            return true;
        }

        private void addDecodeTask(Message msg) {
            final DecodeTask decodeTask = (DecodeTask) msg.obj;
            if (decodeTask.type == DecodeTask.TYPE_PAGE) {
                DecodeTask old = pageTasks.put(decodeTask.decodeKey, decodeTask);
                if (old != null) {
                    Log.d(TAG, String.format("old page task:%s-%s", pageTasks.size(), old));
                }
            } else {
                DecodeTask old = nodeTasks.put(decodeTask.decodeKey, decodeTask);
                if (old != null) {
                    Log.d(TAG, String.format("old node task:%s-%s", nodeTasks.size(), old));
                }
            }
            if (pageTasks.size() + nodeTasks.size() <= 1) {
                mHandler.sendEmptyMessage(MSG_DECODE_SELECT);
            }
        }

        private void selectDecodeTask(Message msg) {
            if (isRecycled) {
                return;
            }

            if (!decodingTasks.isEmpty()) {
                Log.d(TAG, String.format("running task>1:%s-%s-%s", decodingTasks.size(), pageTasks.size(), nodeTasks.size()));
                return;
            }

            DecodeTask selectTask = null;
            if (!pageTasks.isEmpty()) {
                Map.Entry<String, DecodeTask> next = pageTasks.entrySet().iterator().next();
                if (null != next) {
                    selectTask = next.getValue();
                    pageTasks.remove(selectTask.decodeKey);
                }
            }
            if (selectTask == null) {
                if (!nodeTasks.isEmpty()) {
                    DecodeTask best = null;
                    for (DecodeTask task : nodeTasks.values()) {
                        if (best == null || task.priority < best.priority) {
                            best = task;
                        }
                    }
                    if (best != null) {
                        selectTask = best;
                        nodeTasks.remove(selectTask.decodeKey);
                    }
                }
            }

            if (selectTask == null) {
                if (!cropTasks.isEmpty()) {
                    selectTask = cropTasks.remove(0);
                    //Log.d(TAG, String.format("no node, crop.task:%s-%s", cropTasks.size(), selectTask));
                    if (selectTask != null) {
                        decodingTasks.put(selectTask.decodeKey, selectTask);
                        mDecodeHandler.sendEmptyMessage(MSG_DECODE_TASK);
                    }
                }
                //Log.d(TAG, String.format("no task:%s-%s", pageTasks.size(), nodeTasks.size()));
            } else {
                decodingTasks.put(selectTask.decodeKey, selectTask);
                mDecodeHandler.sendEmptyMessage(MSG_DECODE_TASK);
            }
        }

        private void cancelDecodeTask(Message msg) {
            String key = (String) msg.obj;
            DecodeTask remove = pageTasks.remove(key);
            if (remove != null) {
                remove.decodeCallback.decodeComplete(null, true, key);
            } else {
                remove = nodeTasks.remove(key);
                if (remove != null) {
                    remove.decodeCallback.decodeComplete(null, false, key);
                }
            }
        }
    };
    private final Handler.Callback mDecodeCallback = new Handler.Callback() {
        public boolean handleMessage(Message msg) {
            DecodeTask selectTask = null;
            synchronized (decodingTasks) {
                if (!decodingTasks.isEmpty()) {
                    Map.Entry<String, DecodeTask> next = decodingTasks.entrySet().iterator().next();
                    if (null != next) {
                        selectTask = next.getValue();
                    }
                }
            }
            if (selectTask == null) {
                mHandler.sendEmptyMessage(MSG_DECODE_SELECT);
            } else {
                try {
                    if (selectTask.crop && null == selectTask.decodeCallback) {
                        processCropTask(selectTask);
                    } else {
                        Log.d(TAG, String.format("add task:%s-%s, %s-%s", selectTask.pageNumber, selectTask.crop, selectTask.decodeKey, selectTask.pageSliceBounds));
                        performDecode(selectTask);
                    }
                } catch (IOException e) {
                    Log.e(TAG, String.format("decode error:%s-%s", selectTask.pageNumber, selectTask.node));
                } finally {
                    decodingTasks.remove(selectTask.decodeKey);
                    mHandler.sendEmptyMessage(MSG_DECODE_SELECT);
                }
            }

            return true;
        }
    };

    public static CodecContext openContext(String path) {
        if (IntentFile.INSTANCE.isEpub(path) || IntentFile.INSTANCE.isMobi(path)
                || IntentFile.INSTANCE.isDocx(path) || IntentFile.INSTANCE.isAzw(path)
                || IntentFile.INSTANCE.isDoc(path)) {
            return new EpubContext();
        } else if (IntentFile.INSTANCE.isMuPdf(path)) {
            return new PdfContext();
        } else if (IntentFile.INSTANCE.isDjvu(path)) {
            return new DjvuContext();
        }
        return null;
    }

    public DecodeServiceBase(CodecContext codecContext) {
        this.codecContext = codecContext;
        if (null == codecContext) {
            return;
        }
        initDecodeThread();
    }

    private void initDecodeThread() {
        HandlerThread handlerThread = new HandlerThread("taskThread");
        handlerThread.start();
        mHandler = new Handler(handlerThread.getLooper(), mCallback);
        handlerThread = new HandlerThread("decodeThread");
        handlerThread.start();
        mDecodeHandler = new Handler(handlerThread.getLooper(), mDecodeCallback);
    }

    public void setContainerView(View containerView) {
        this.containerView = containerView;
    }

    private void cacheCoverIfNeeded() {
        try {
            if (TextUtils.isEmpty(path)) {
                return;
            }
            if (null != BitmapCache.getInstance().getBitmap(path)) {
                return;
            }
            if (null == document || document.getPageCount() <= 0) {
                return;
            }

            DecodeCallback callback = new DecodeCallback() {
                @Override
                public void decodeComplete(Bitmap bitmap, boolean isThumb, Object args) {
                    FetcherCache.Companion.cacheBitmap(path, bitmap);
                }

                @Override
                public boolean shouldRender(int pageNumber, boolean isFullPage) {
                    return true;
                }
            };
            DecodeTask task = new DecodeTask(null, false, 0, callback, 1f, path, null, 270, 40);
            CodecPage vuPage = getPage(0);
            if (null == vuPage) {
                return;
            }
            decodeThumb(task, vuPage);
        } catch (Exception e) {
            Logcat.longLog(TAG, String.format("缓存封面失败:%s", e.getMessage()));
        }
    }

    public CodecDocument open(String path, boolean cachePage, boolean crop) {
        return open(path, cachePage, crop ? CropMode.AUTO : CropMode.NONE);
    }

    public CodecDocument open(String path, boolean cachePage, int cropMode) {
        this.path = path;
        this.cachePage = cachePage;
        this.cropMode = cropMode;
        aPageList.clear();
        long start = System.currentTimeMillis();
        document = codecContext.openDocument(path);
        if (null == document) {
            return null;
        }
        int count = document.getPageCount();
        cacheCoverIfNeeded();
        APageSizeLoader.PageSizeBean psb = APageSizeLoader.INSTANCE.loadPageSizeFromFile(count, path);
        if (null != psb && null != psb.getList()) {
            List<APage> cached = psb.getList();
            for (APage page : cached) {
                page.applyCropMode(cropMode);
            }
            pageSizeBean = psb;
            pageSizeBean.setCrop(CropMode.INSTANCE.isEnabled(cropMode));
            pageSizeBean.setCropMode(cropMode);
            aPageList.addAll(cached);
            if (cropMode == CropMode.AUTO && cachePage) {
                createCropTasksForAllPages();
            }
            return document;
        } else {
            pageSizeBean = new APageSizeLoader.PageSizeBean();
            pageSizeBean.setCrop(CropMode.INSTANCE.isEnabled(cropMode));
            pageSizeBean.setCropMode(cropMode);
            pageSizeBean.setList(aPageList);
        }
        try {
            for (int i = 0; i < count; i++) {
                CodecPage codecPage = document.getPage(i);
                APage aPage = new APage(i, codecPage.getWidth(), codecPage.getHeight(), 1f);
                aPage.applyCropMode(cropMode);
                aPageList.add(aPage);
                codecPage.recycle();
            }

            if (cachePage) {
                APageSizeLoader.INSTANCE.savePageSizeToFile(cropMode, path, aPageList);
            }
            if (cropMode == CropMode.AUTO && cachePage) {
                createCropTasksForAllPages();
            }
        } catch (Exception e) {
            Log.e(TAG, e.getMessage());
            path = null;
            aPageList.clear();
            cachePage = false;
        }
        Log.d(TAG, String.format("open.cos:%s", (System.currentTimeMillis() - start)));
        return document;
    }

    public APageSizeLoader.PageSizeBean getPageSizeBean() {
        return pageSizeBean;
    }

    @Override
    public int getCropMode() {
        return cropMode;
    }

    @Override
    public void applyManualCrop(Rect bounds) {
        applyManualCrop(bounds, -1);
    }

    @Override
    public void applyManualCrop(Rect bounds, int pageParity) {
        if (bounds == null || bounds.width() <= 0 || bounds.height() <= 0) {
            return;
        }
        synchronized (documentLock) {
            if (isRecycled) {
                return;
            }
            cropMode = CropMode.MANUAL;
            List<APage> list = aPageList;
            for (APage page : list) {
                if (pageParity >= 0 && (page.index & 1) != pageParity) {
                    continue;
                }
                int left = Math.max(0, Math.min(bounds.left, (int) page.getWidth()));
                int top = Math.max(0, Math.min(bounds.top, (int) page.getHeight()));
                int right = Math.max(left, Math.min(bounds.right, (int) page.getWidth()));
                int bottom = Math.max(top, Math.min(bounds.bottom, (int) page.getHeight()));
                if (right <= left || bottom <= top) {
                    continue;
                }
                Rect pageBounds = new Rect(left, top, right, bottom);
                page.setManualCropBounds(pageBounds);
                page.applyCropMode(CropMode.MANUAL);
            }
            if (null != pageSizeBean) {
                pageSizeBean.setCrop(true);
                pageSizeBean.setCropMode(CropMode.MANUAL);
            }
            if (cachePage) {
                APageSizeLoader.INSTANCE.savePageSizeToFile(cropMode, path, list);
            }
        }
    }

    @Override
    public Bitmap renderPagePreview(int page, int maxSize) {
        synchronized (documentLock) {
            if (isRecycled || page < 0 || page >= aPageList.size() || document == null) {
                return null;
            }
            APage aPage = aPageList.get(page);
            CodecPage vuPage = getPage(page);
            if (vuPage == null) {
                return null;
            }
            if (vuPage.isRecycle()) {
                vuPage.loadPage(page);
            }
            float pageWidth = aPage.getWidth(false);
            float pageHeight = aPage.getHeight(false);
            if (pageWidth <= 0f || pageHeight <= 0f) {
                return null;
            }
            int outWidth;
            int outHeight;
            if (pageWidth >= pageHeight) {
                outWidth = maxSize;
                outHeight = Math.max(1, (int) (maxSize * pageHeight / pageWidth));
            } else {
                outHeight = maxSize;
                outWidth = Math.max(1, (int) (maxSize * pageWidth / pageHeight));
            }
            float scale = outWidth / pageWidth;
            return vuPage.renderBitmap(
                    new Rect(0, 0, vuPage.getWidth(), vuPage.getHeight()),
                    outWidth, outHeight, new RectF(0, 0, 1, 1), scale, false);
        }
    }

    @Override
    public boolean relayout(ReflowStyle style) {
        if (!(document instanceof EpubDocument)) {
            return false;
        }
        synchronized (documentLock) {
            if (isRecycled || document == null) {
                return false;
            }
            layoutVersion++;
            int len = pages.size();
            for (int i = 0; i < len; i++) {
                SoftReference<CodecPage> reference = pages.valueAt(i);
                CodecPage page = reference != null ? reference.get() : null;
                if (page != null) {
                    page.recycle();
                }
            }
            pages.clear();
            pageEvictionQueue.clear();
            if (!((EpubDocument) document).applyReflowStyle(style)) {
                return false;
            }
            int count = document.getPageCount();
            List<APage> newList = new ArrayList<>(count);
            try {
                for (int i = 0; i < count; i++) {
                    CodecPage codecPage = document.getPage(i);
                    if (codecPage == null) {
                        continue;
                    }
                    newList.add(new APage(i, codecPage.getWidth(), codecPage.getHeight(), 1f));
                    codecPage.recycle();
                }
            } catch (Exception e) {
                Log.e(TAG, String.format("relayout error:%s", e.getMessage()));
                return false;
            }
            if (newList.isEmpty()) {
                return false;
            }
            aPageList = newList;
            APageSizeLoader.PageSizeBean bean = new APageSizeLoader.PageSizeBean();
            bean.setList(newList);
            bean.setCrop(CropMode.INSTANCE.isEnabled(cropMode));
            bean.setCropMode(cropMode);
            pageSizeBean = bean;
            if (cachePage) {
                APageSizeLoader.INSTANCE.savePageSizeToFile(cropMode, path, newList);
            }
            if (cropMode == CropMode.AUTO && cachePage) {
                createCropTasksForAllPages();
            }
            return true;
        }
    }

    @Override
    public void resetCrop() {
        for (var page : aPageList) {
            page.setAutoCropBounds(null);
            page.setManualCropBounds(null);
            page.setCropBounds(null);
        }
        APageSizeLoader.INSTANCE.deletePageSizeFromFile(path);
    }

    private Rect cropPage(CodecPage vuPage) {
        int width = 300;
        float ratio = 1f * vuPage.getWidth() / width;
        int height = (int) (vuPage.getHeight() / ratio);
        Bitmap thumb = vuPage.renderBitmap(
                new Rect(0, 0, vuPage.getWidth(), vuPage.getHeight()),
                width,
                height,
                new RectF(0, 0, 1, 1),
                1 / ratio,
                false);

        Rect cropBounds = SmartCropUtils.INSTANCE.detectSmartCropBounds(thumb);
        BitmapPool.getInstance().release(thumb);

        int leftBound = (int) (cropBounds.left * ratio);
        int topBound = (int) (cropBounds.top * ratio);
        int resultW = (int) (cropBounds.width() * ratio);
        int resultH = (int) (cropBounds.height() * ratio);
        Rect rect = new Rect(leftBound, topBound, leftBound + resultW, topBound + resultH);
        return rect;
    }

    public CodecDocument getDocument() {
        return document;
    }

    public void setDocument(CodecDocument document) {
        this.document = document;
        if (null != mHandler) {
            mHandler.sendEmptyMessage(MSG_DECODE_FINISH);
            mHandler.getLooper().quit();
        }
        initDecodeThread();
    }

    public void decodePage(String decodeKey, PageTreeNode node, boolean crop, int pageNumber, final DecodeCallback decodeCallback, float zoom, RectF pageSliceBounds) {
        final DecodeTask decodeTask = new DecodeTask(node, crop, pageNumber, decodeCallback, zoom, decodeKey, pageSliceBounds, 0, 0f);
        decodeTask.priority = node != null ? node.getDecodePriority() : 0;
        decodeTask.layoutVersion = layoutVersion;
        Message message = Message.obtain();
        message.obj = decodeTask;
        message.what = MSG_DECODE_START;
        mHandler.sendMessage(message);
    }

    public void stopDecoding(String decodeKey) {
        if (isRecycled) {
            return;
        }
        pageTasks.remove(decodeKey);
        Message message = Message.obtain();
        message.obj = decodeKey;
        message.what = MSG_DECODE_CANCEL;
        mHandler.sendMessage(message);
    }

    private void performDecode(DecodeTask task) throws IOException {
        if (task.layoutVersion != layoutVersion) {
            task.decodeCallback.decodeComplete(null, task.type == DecodeTask.TYPE_PAGE, task.decodeKey);
            return;
        }
        synchronized (documentLock) {
            if (isRecycled || isTaskDead(task)) {
                return;
            }
            if (task.layoutVersion != layoutVersion
                    || task.pageNumber < 0 || task.pageNumber >= aPageList.size()) {
                task.decodeCallback.decodeComplete(null, task.type == DecodeTask.TYPE_PAGE, task.decodeKey);
                return;
            }
            CodecPage vuPage = getPage(task.pageNumber);
            preloadNextPage(task.pageNumber);

            if (vuPage.isRecycle()) {
                vuPage.loadPage(task.pageNumber);
            }

            if (task.type == DecodeTask.TYPE_PAGE) {
                decodeThumb(task, vuPage);
                return;
            }

            //如果直接取,有可能在release池中,被换成其它的图片了
            Bitmap bitmap = null;//BitmapCache.getInstance().removeNode(task.decodeKey);
            if (null != bitmap) {
                finishDecoding(task, bitmap);
                return;
            }
            if (isTaskDead(task)) {
                return;
            }

            APage aPage = aPageList.get(task.pageNumber);

            if (null != task.node && task.node.page.links == null) {
                task.node.page.links = vuPage.getPageLinks();
            }

            //Log.d(TAG, String.format("renderBitmap:%s, slice:%s, rect:%s", task.pageNumber, task.pageSliceBounds, rect));
            Rect cropBounds;
            if (task.crop) {
                cropBounds = aPage.getCropBounds();
                if (cropBounds == null) {
                    if (cropMode == CropMode.AUTO) {
                        cropBounds = cropPage(vuPage);
                        aPage.setAutoCropBounds(cropBounds);
                        aPage.applyCropMode(CropMode.AUTO);
                    } else {
                        cropBounds = new Rect(0, 0, (int) aPage.getWidth(), (int) aPage.getHeight());
                    }
                }
            } else {
                cropBounds = new Rect(0, 0, (int) aPage.getWidth(), (int) aPage.getHeight());
            }

            //scale需要在切边后计算,否则缩放值是不对
            float scale = calculateScale(aPage, task.crop) * task.zoom;
            Rect rect = getScaledSize(task, aPage, scale, task.crop);
            bitmap = vuPage.renderBitmap(
                    cropBounds,
                    rect.width(), rect.height(), task.pageSliceBounds, scale, true);
            //if (null != bitmap) {
            //    BitmapCache.getInstance().addNodeBitmap(task.decodeKey, bitmap);
            //}
            if (isTaskDead(task)) {
                //Log.d(TAG, "decode bitmap dead:" + task);
                BitmapPool.getInstance().release(bitmap);
                return;
            }

            finishDecoding(task, bitmap);
        }
    }

    private void decodeThumb(DecodeTask task, CodecPage vuPage) {
        Bitmap thumb = BitmapCache.getInstance().getBitmap(task.decodeKey);
        if (null != thumb) {
            updateThumb(task, thumb);
        } else {
            float xs = 0f;
            if (oriention == DocumentView.VERTICAL) {
                int targetWidth = null != containerView ? getTargetWidth() : 0;
                if (targetWidth > 0) {
                    xs = 1.0f * targetWidth / vuPage.getWidth() / 4;
                }
            } else {
                int targetHeight = null != containerView ? getTargetHeight() : 0;
                if (targetHeight > 0) {
                    xs = 1.0f * targetHeight / vuPage.getHeight() / 4;
                }
            }
            if (xs <= 0f || vuPage.getWidth() <= 0) {
                //容器还未布局时getWidth/getHeight为0,不能按0缩放,否则只会生成无效的1x1封面
                xs = vuPage.getWidth() > 0 ? 270f / vuPage.getWidth() : 1f;
            }
            int width = Math.max(1, (int) (xs * vuPage.getWidth()));
            int height = Math.max(1, (int) (xs * vuPage.getHeight()));
            Log.d(TAG, String.format("decodeThumb:%s, w-h:%s-%s-%s, %s", task.pageNumber, width, height, xs, task.decodeKey));
            thumb = vuPage.renderBitmap(
                    new Rect(0, 0, vuPage.getWidth(), vuPage.getHeight()),
                    width,
                    height,
                    new RectF(0, 0, 1, 1),
                    xs,
                    false);
            //PDFUtils.saveBitmapToFile(thumb, new File(Environment.getExternalStorageDirectory().getAbsolutePath() + "/book/" + task.pageNumber + "-" + System.currentTimeMillis() + ".png"));
            if (null != thumb) {
                BitmapCache.getInstance().addBitmap(task.decodeKey, thumb);
            }
            //if (isTaskDead(task)) {
            //    return;
            //}
            updateThumb(task, thumb);
        }
    }

    public Bitmap decodeThumb(int page) {
        synchronized (documentLock) {
            if (page < 0 || page >= aPageList.size()) {
                return null;
            }
            APage aPage = aPageList.get(page);
            boolean useCrop = CropMode.INSTANCE.isEnabled(cropMode);
            float scale = calculateScale(aPage, useCrop) * 1;
            CodecPage vuPage = getPage(page);
            Rect rect = new Rect();
            rect.right = getScaledWidth(aPage, scale, useCrop);
            rect.bottom = getScaledHeight(aPage, scale, useCrop);

            Rect cropBounds;
            if (useCrop) {
                cropBounds = aPage.getCropBounds();
                if (cropBounds == null) {
                    if (cropMode == CropMode.AUTO) {
                        cropBounds = cropPage(vuPage);
                        aPage.setAutoCropBounds(cropBounds);
                        aPage.applyCropMode(CropMode.AUTO);
                    } else {
                        cropBounds = new Rect(0, 0, (int) aPage.getWidth(), (int) aPage.getHeight());
                    }
                }
            } else {
                cropBounds = new Rect(0, 0, (int) aPage.getWidth(), (int) aPage.getHeight());
            }
            Bitmap thumb = vuPage.renderBitmap(
                    cropBounds,
                    rect.width(), rect.height(), new RectF(0, 0, 1.0f, 1.0f), scale, false);

            //Log.d(TAG, String.format("decodeThumb:%s, %s-%s-%s", page, scale, cropBounds, rect));
            return thumb;
        }
    }

    Rect getScaledSize(final DecodeTask task, final APage vuPage, float scale, boolean crop) {
        Rect rect = new Rect();
        rect.right = getScaledWidth(task, vuPage, scale, crop);
        rect.bottom = getScaledHeight(task, vuPage, scale, crop);

        return rect;
    }

    private int getScaledHeight(DecodeTask task, APage vuPage, float scale, boolean crop) {
        int fullHeight = getScaledHeight(vuPage, scale, crop);
        int top = Math.round(fullHeight * task.pageSliceBounds.top);
        int bottom = Math.round(fullHeight * task.pageSliceBounds.bottom);
        return Math.max(1, bottom - top);
    }

    private int getScaledWidth(DecodeTask task, APage vuPage, float scale, boolean crop) {
        int fullWidth = getScaledWidth(vuPage, scale, crop);
        int left = Math.round(fullWidth * task.pageSliceBounds.left);
        int right = Math.round(fullWidth * task.pageSliceBounds.right);
        return Math.max(1, right - left);
    }

    private int getScaledHeight(APage vuPage, float scale, boolean crop) {
        return (int) (scale * vuPage.getHeight(crop));
    }

    private int getScaledWidth(APage vuPage, float scale, boolean crop) {
        return (int) (scale * vuPage.getWidth(crop));
    }

    private float calculateScale(APage codecPage, boolean crop) {
        if (oriention == DocumentView.VERTICAL) {
            return 1.0f * getTargetWidth() / codecPage.getWidth(crop);
        } else {
            return 1.0f * getTargetHeight() / codecPage.getHeight(crop);
        }
    }

    private void finishDecoding(DecodeTask task, Bitmap bitmap) {
        updateImage(task, bitmap);
        //stopDecoding(task.decodeKey);
    }

    private void preloadNextPage(int pageNumber) {
        final int nextPage = pageNumber + 1;
        if (nextPage >= getPageCount()) {
            return;
        }
        getPage(nextPage);
    }

    public CodecPage getPage(int pageIndex) {
        synchronized (documentLock) {
            if (null == pages.get(pageIndex) || pages.get(pageIndex).get() == null) {
                pages.put(pageIndex, new SoftReference<>(document.getPage(pageIndex)));
                pageEvictionQueue.remove(pageIndex);
                pageEvictionQueue.offer(pageIndex);
                if (pageEvictionQueue.size() > PAGE_POOL_SIZE) {
                    Integer evictedPageIndex = pageEvictionQueue.poll();
                    CodecPage evictedPage = pages.get(evictedPageIndex).get();
                    pages.remove(evictedPageIndex);
                    if (evictedPage != null) {
                        evictedPage.recycle();
                    }
                }
            }
            return pages.get(pageIndex).get();
        }
    }

    public APage getAPage(int pageIndex) {
        List<APage> list = aPageList;
        if (pageIndex < 0 || pageIndex >= list.size()) {
            return null;
        }
        return list.get(pageIndex);
    }

    public List<OutlineLink> getOutlines() {
        return document.loadOutline();
    }

    public void setOriention(int oriention) {
        this.oriention = oriention;
    }

    private void createCropTasksForAllPages() {
        cropTasks.clear();
        if (cropMode != CropMode.AUTO) {
            return;
        }
        List<APage> list = aPageList;
        for (int i = 0; i < list.size(); i++) {
            APage page = list.get(i);
            if (page.getAutoCropBounds() == null) {
                String key = "";
                DecodeTask cropTask = new DecodeTask(null, true, page.index, null, 1f, key, null, 0, 1f);
                cropTask.layoutVersion = layoutVersion;
                cropTasks.add(cropTask);
            }
        }
    }

    private void processCropTask(DecodeTask task) {
        synchronized (documentLock) {
            if (isRecycled || task.layoutVersion != layoutVersion || cropMode != CropMode.AUTO) {
                return;
            }
            if (task.pageNumber < 0 || task.pageNumber >= aPageList.size()) {
                return;
            }

            CodecPage vuPage = getPage(task.pageNumber);
            APage aPage = aPageList.get(task.pageNumber);
            if (task.crop) {
                Rect cropBounds = aPage.getAutoCropBounds();
                if (cropBounds == null) {
                    cropBounds = cropPage(vuPage);
                    aPage.setAutoCropBounds(cropBounds);
                    //Log.d(TAG, String.format("processCropTask:%s, %s", task.pageNumber, cropBounds));
                } else {
                    //Log.d(TAG, String.format("don't processCropTask:%s", task.pageNumber));
                }
                aPage.applyCropMode(cropMode);
            }
            if (cropTasks.isEmpty()) {
                if (cachePage) {
                    List<APage> list = aPageList;
                    Log.d(TAG, String.format("processCropTask.save:%s->%s", task.pageNumber, list.size()));
                    APageSizeLoader.INSTANCE.savePageSizeToFile(cropMode, path, list);
                }
            }
        }
    }

    private int getTargetWidth() {
        return containerView.getWidth();
    }

    private int getTargetHeight() {
        return containerView.getHeight();
    }

    public int getEffectivePagesWidth(int index, boolean crop) {
        //final CodecPage page = getPage();
        final APage page = aPageList.get(index);
        return getScaledWidth(page, calculateScale(page, crop), crop);
    }

    public int getEffectivePagesHeight(int index, boolean crop) {
        final APage page = aPageList.get(index);
        return getScaledHeight(page, calculateScale(page, crop), crop);
    }

    public int getPageWidth(int pageIndex, boolean crop) {
        List<APage> list = aPageList;
        if (pageIndex < 0 || pageIndex >= list.size()) {
            return 0;
        }
        return (int) list.get(pageIndex).getWidth(crop);
    }

    public int getPageHeight(int pageIndex, boolean crop) {
        List<APage> list = aPageList;
        if (pageIndex < 0 || pageIndex >= list.size()) {
            return 0;
        }
        return (int) list.get(pageIndex).getHeight(crop);
    }

    private void updateImage(final DecodeTask task, Bitmap bitmap) {
        task.decodeCallback.decodeComplete(bitmap, false, task.decodeKey);
    }

    private void updateThumb(final DecodeTask task, Bitmap bitmap) {
        task.decodeCallback.decodeComplete(bitmap, true, task.decodeKey);
    }

    private boolean skipInvisible(DecodeTask task, boolean isFullPage) {
        if (!task.decodeCallback.shouldRender(task.pageNumber, isFullPage)) {
            //Log.d(TAG, String.format("should not Render:%s- waiting:%s", task.pageNumber, decodingFutures.size()));
            stopDecoding(task.decodeKey);
            return true;
        }
        return false;
    }

    private boolean isTaskDead(DecodeTask task) {
        boolean isPage = task.type == DecodeTask.TYPE_PAGE;
        if (skipInvisible(task, isPage)) {
            return true;
        }
        return false;
    }

    public int getPageCount() {
        synchronized (documentLock) {
            if (document == null) {
                return 0;
            }
            return document.getPageCount();
        }
    }

    public void recycle() {
        Log.d(TAG, String.format("recycle:%s-%s, %s", cachePage, path, aPageList));

        if (cachePage && !TextUtils.isEmpty(path) && aPageList != null && !aPageList.isEmpty()) {
            APageSizeLoader.INSTANCE.savePageSizeToFile(cropMode, path, aPageList);
        }

        if (null != mHandler) {
            mHandler.sendEmptyMessage(MSG_DECODE_FINISH);
            mHandler.getLooper().quit();
        }
        if (null != mDecodeHandler) {
            mDecodeHandler.getLooper().quit();
        }
        synchronized (nodeTasks) {
            isRecycled = true;
        }
        for (String key : nodeTasks.keySet()) {
            stopDecoding(key);
        }
        new Thread(() -> {
            int len = pages.size();
            SoftReference<CodecPage> codecPageSoftReference;
            for (int i = 0; i < len; i++) {
                codecPageSoftReference = pages.valueAt(i);
                CodecPage page = codecPageSoftReference.get();
                if (page != null) {
                    page.recycle();
                }
            }
            if (null != document) {
                document.recycle();
            }
            if (null != codecContext) {
                codecContext.recycle();
            }
            BitmapPool.getInstance().clear();
        }).start();
    }

    //=========================

    @Override
    public String getSelectedText(int pageIndex, float startX, float startY, float endX, float endY) {
        try {
            CodecPage codecPage = getPage(pageIndex);
            if (codecPage == null) {
                Log.d(TAG, String.format("getSelectedText: 页面%d的CodecPage为空", pageIndex));
                return "";
            }

            // 直接调用接口方法
            String selectedText = codecPage.getSelectedText(startX, startY, endX, endY);
            Log.d(TAG, String.format("getSelectedText: 页面%d, 选中文本长度: %d",
                    pageIndex, selectedText != null ? selectedText.length() : 0));
            return selectedText;
        } catch (Exception e) {
            Log.e(TAG, "getSelectedText异常: " + e.getMessage());
            return "";
        }
    }

    @Override
    public List<String> getSelectedText(int startIndex, int endIndex) {
        List<String> list = new ArrayList<>();
        try {
            for (int i = startIndex; i <= endIndex; i++) {
                CodecPage codecPage = getPage(i);
                if (codecPage == null) {
                    Log.d(TAG, String.format("getSelectedText: 页面%d的CodecPage为空", i));
                    return list;
                }

                List<ReflowBean> reflowBeans = codecPage.getReflowBean();
                Log.d(TAG, String.format("page: 页面%d, 文本长度: %d",
                        i, reflowBeans != null ? reflowBeans.size() : 0));
                StringBuilder sb = new StringBuilder();
                for (ReflowBean bean : reflowBeans) {
                    sb.append(bean.getData());
                }
                list.add(sb.toString());
            }
            return list;
        } catch (Exception e) {
            Log.e(TAG, "getSelectedText异常: " + e.getMessage());
            return list;
        }
    }

    @Override
    public List<RectF> getTextSelectionRects(int pageIndex, float startX, float startY, float endX, float endY) {
        List<RectF> rects = new ArrayList<>();
        try {
            CodecPage codecPage = getPage(pageIndex);
            if (codecPage == null) {
                Log.d(TAG, String.format("getTextSelectionRects: 页面%d的CodecPage为空", pageIndex));
                return rects;
            }

            // 直接调用接口方法
            rects = codecPage.getTextSelectionRects(startX, startY, endX, endY);
            Log.d(TAG, String.format("getTextSelectionRects: 页面%d, 找到%d个矩形区域",
                    pageIndex, rects.size()));
            return rects;
        } catch (Exception e) {
            Log.e(TAG, "getTextSelectionRects异常: " + e.getMessage());
            return rects;
        }
    }

}