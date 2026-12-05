package cn.archko.pdf.imagedroid.codec;

import android.graphics.*;
import android.util.Log;

import com.archko.reader.image.TiffInfo;
import com.archko.reader.image.TiffLoader;

import org.vudroid.core.codec.CodecPage;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import cn.archko.pdf.core.common.IntentFile;
import cn.archko.pdf.core.entity.ReflowBean;
import cn.archko.pdf.core.link.Hyperlink;

public class AlbumPage implements CodecPage {

    public static final int MAX_WIDTH = 768;
    private long pageHandle = -1;
    int pageWidth;
    int pageHeight;
    private BitmapRegionDecoder decoder;
    private String path;
    private TiffLoader tiffLoader;
    private boolean isTiff = false;

    static AlbumPage createPage(String fname, int pageno) {
        AlbumPage pdfPage = new AlbumPage(pageno, fname);
        return pdfPage;
    }

    public AlbumPage(long pageno, String fname) {
        this.pageHandle = pageno;
        this.path = fname;
        isTiff = IntentFile.INSTANCE.isTiffImage(fname);
    }

    public int getWidth() {
        if (pageWidth == 0) {
            decodeBound();
        }
        return pageWidth;
    }

    private void decodeBound() {
        if (isTiff) {
            if (tiffLoader == null) {
                tiffLoader = new TiffLoader();
            }
            tiffLoader.openTiff(path);
            TiffInfo tiffInfo = tiffLoader.getTiffInfo();
            pageWidth = tiffInfo.getWidth();
            pageHeight = tiffInfo.getHeight();
        } else {
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(path, options);
            pageWidth = options.outWidth;
            pageHeight = options.outHeight;
        }
    }

    public int getHeight() {
        if (pageHeight == 0) {
            decodeBound();
        }
        return pageHeight;
    }

    public void loadPage(int pageno) {
        if (isTiff) {
            if (tiffLoader == null) {
                tiffLoader = new TiffLoader();
            }
        } else if (null == decoder || decoder.isRecycled()) {
            try {
                decoder = BitmapRegionDecoder.newInstance(path, false);
            } catch (IOException e) {
                Log.d("TAG", "loadPage.error,", e);
            }
        }
    }

    @Override
    public String getSelectedText(float startX, float startY, float endX, float endY) {
        return "";
    }

    @Override
    public List<RectF> getTextSelectionRects(float startX, float startY, float endX, float endY) {
        return Collections.emptyList();
    }

    /**
     * 解码
     *
     * @param width           一个页面的宽
     * @param height          一个页面的高
     * @param pageSliceBounds 每个页面的边框
     * @param scale           缩放级别
     * @return 位图
     */
    public Bitmap renderBitmap(Rect cropBound, int width, int height, RectF pageSliceBounds, float scale) {
        if (!isTiff) {
            return renderImageBitmap(cropBound, width, height, pageSliceBounds, scale);
        } else {
            return renderTifBitmap(cropBound, width, height, pageSliceBounds, scale);
        }
    }

    public Bitmap renderImageBitmap(Rect cropBound, int width, int height, RectF pageSliceBounds, float scale) {
        loadPage(0);

        if (pageHeight == 0 || pageWidth == 0) {
            decodeBound();
        }

        //pageSliceBounds=1.0 是缩略图/整页:固定用 MAX_WIDTH 做上限,不按原图或请求尺寸放大,
        //否则超长图(如3000x100000)会被解成一张很高的大图导致OOM
        if (pageSliceBounds.width() == 1.0f && pageSliceBounds.height() == 1.0f) {
            int sample = 1;
            while (pageWidth / sample > MAX_WIDTH || pageHeight / sample > MAX_WIDTH) {
                sample *= 2;
            }
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inSampleSize = sample;
            Bitmap bitmap = BitmapFactory.decodeFile(path, options);
            Log.d("TAG", String.format("page:%s, page.w-h:%s-%s, sample:%s, out:%s-%s",
                    pageHandle, pageWidth, pageHeight, sample,
                    bitmap != null ? bitmap.getWidth() : -1, bitmap != null ? bitmap.getHeight() : -1));
            return bitmap;
        } else {
            //按slice边界取区域,相邻块共用同一条边界,避免长图拼接出现1px缝隙
            int patchX = Math.round(pageSliceBounds.left * pageWidth);
            int patchY = Math.round(pageSliceBounds.top * pageHeight);
            int endX = Math.round(pageSliceBounds.right * pageWidth);
            int endY = Math.round(pageSliceBounds.bottom * pageHeight);

            // 确保区域不超出边界
            patchX = Math.max(0, Math.min(patchX, pageWidth));
            patchY = Math.max(0, Math.min(patchY, pageHeight));
            endX = Math.max(patchX + 1, Math.min(endX, pageWidth));
            endY = Math.max(patchY + 1, Math.min(endY, pageHeight));

            BitmapFactory.Options options = new BitmapFactory.Options();
            Rect rect = new Rect(patchX, patchY, endX, endY);
            
            // 检查rect的宽高是否小于1
            if (rect.width() < 1 || rect.height() < 1) {
                // 创建1024x800的错误位图，中间绘制error文字
                Bitmap errorBitmap = Bitmap.createBitmap(1024, 800, Bitmap.Config.ARGB_8888);
                Canvas canvas = new Canvas(errorBitmap);
                
                // 填充背景
                canvas.drawColor(Color.LTGRAY);
                
                // 绘制error文字
                Paint paint = new Paint();
                paint.setColor(Color.RED);
                paint.setTextSize(40);
                paint.setTextAlign(Paint.Align.CENTER);
                paint.setAntiAlias(true);
                
                // 计算文字居中位置
                float x = errorBitmap.getWidth() / 2f;
                float y = errorBitmap.getHeight() / 2f - (paint.descent() + paint.ascent()) / 2f;
                canvas.drawText("error", x, y, paint);
                
                return errorBitmap;
            }
            
            options.inSampleSize = calculateInSampleSizeForRegion(rect, width, height);
            //Log.d("TAG", String.format("page:%s, w-h:%s-%s, region.w-h:%s-%s, patch:%s-%s, sample:%s, %s, rect:%s, %s",
            //        pageHandle, pageW, pageH, width, height, patchX, patchY, options.inSampleSize, pageSliceBounds, rect, path));
            Bitmap bitmap = null;
            try {
                bitmap = decoder.decodeRegion(rect, options);
            } catch (Exception e) {
                Log.d("TAG", String.format("错误:%s, w-h:%s-%s, 区域:w-h:%s-%s, region.w-h:%s-%s, patch:%s-%s, sample:%s, %s, rect:%s, %s",
                        pageHandle, pageWidth, pageHeight, rect.width(), rect.height(), width, height, patchX, patchY, options.inSampleSize, pageSliceBounds, rect, path));

                Log.e("TAG", String.format("decode.error:%s", e));
                bitmap = Bitmap.createBitmap(Math.max(1, width), Math.max(1, height), Bitmap.Config.RGB_565);
            }
            return bitmap;
        }
    }

    public Bitmap renderTifBitmap(Rect cropBound, int width, int height, RectF pageSliceBounds, float scale) {
        loadPage(0);

        if (pageHeight == 0 || pageWidth == 0) {
            decodeBound();
        }

        //cropBound是原始坐标下的有效区域,scale也是按裁剪后的尺寸算的,
        //区域必须用cropBound做基准,否则 区域*scale 会被放大(整页pageWidth/裁剪宽)而造成巨图OOM
        int srcLeft = 0;
        int srcTop = 0;
        int srcWidth = pageWidth;
        int srcHeight = pageHeight;
        if (cropBound != null && cropBound.width() > 0 && cropBound.height() > 0) {
            srcLeft = cropBound.left;
            srcTop = cropBound.top;
            srcWidth = cropBound.width();
            srcHeight = cropBound.height();
        }

        //按slice边界取区域,相邻块共用同一条边界,避免长图拼接出现1px缝隙
        int patchX = srcLeft + Math.round(pageSliceBounds.left * srcWidth);
        int patchY = srcTop + Math.round(pageSliceBounds.top * srcHeight);
        int endX = srcLeft + Math.round(pageSliceBounds.right * srcWidth);
        int endY = srcTop + Math.round(pageSliceBounds.bottom * srcHeight);
        int pageW = Math.max(1, endX - patchX);
        int pageH = Math.max(1, endY - patchY);

        //以调用方请求的 width/height 作为输出上界,scale 不一致时也不会解出超过目标尺寸的巨图
        float decodeScale = scale;
        if (decodeScale > 0f) {
            float maxScaleW = Math.max(1, width) / (float) pageW;
            float maxScaleH = Math.max(1, height) / (float) pageH;
            decodeScale = Math.min(decodeScale, Math.min(maxScaleW, maxScaleH));
        }
        if (decodeScale <= 0f) {
            decodeScale = 1f;
        }

        //pageSliceBounds=1.0 是缩略图/整页:输出宽高都不能超过 MAX_WIDTH,避免超长图解成巨图
        if (pageSliceBounds.width() == 1.0f && pageSliceBounds.height() == 1.0f) {
            float capScale = Math.min(MAX_WIDTH / (float) pageW, MAX_WIDTH / (float) pageH);
            decodeScale = Math.min(decodeScale, capScale);
        }

        int bitmapWidth = Math.max(1, Math.round(pageW * decodeScale));
        int bitmapHeight = Math.max(1, Math.round(pageH * decodeScale));

        Log.d("TAG", String.format("tiff.decode:%s, page.w-h:%s-%s, crop:%s, region.w-h:%s-%s, out.w-h:%s-%s, req:%s-%s, scale:%s, decodeScale:%s, %s",
                pageHandle, pageWidth, pageHeight, cropBound, pageW, pageH, bitmapWidth, bitmapHeight,
                width, height, scale, decodeScale, pageSliceBounds));
        Bitmap bitmap = null;
        try {
            bitmap = tiffLoader.decodeRegionToBitmap(
                    patchX,
                    patchY,
                    pageW,
                    pageH,
                    decodeScale
            );
        } catch (Exception e) {
            Log.d("TAG", String.format("tiff错误:%s, w-h:%s-%s, region.w-h:%s-%s, patch:%s-%s, %s",
                    pageHandle, pageWidth, pageHeight, width, height, patchX, patchY, pageSliceBounds));

            Log.e("TAG", String.format("decode.tiff.error:%s", e));
            bitmap = Bitmap.createBitmap(Math.max(1, width), Math.max(1, height), Bitmap.Config.RGB_565);
        }
        return bitmap;
    }

    private int calculateInSampleSizeForRegion(
            android.graphics.Rect region,
            int reqWidth,
            int reqHeight
    ) {
        int regionWidth = region.width();
        int regionHeight = region.height();
        //请求尺寸为0时(布局未完成)会导致死循环,这里兜底
        reqWidth = Math.max(1, reqWidth);
        reqHeight = Math.max(1, reqHeight);
        if (regionWidth <= 0 || regionHeight <= 0) {
            return 1;
        }
        var inSampleSize = 1;
        //按请求尺寸做上界:解码结果两个方向都不能超过请求尺寸,否则长/宽比很大的区域会解出巨图OOM
        while ((regionWidth / inSampleSize) > reqWidth || (regionHeight / inSampleSize) > reqHeight) {
            inSampleSize *= 2;
        }

        return inSampleSize;
    }

    public List<Hyperlink> getPageLinks() {
        List<Hyperlink> hyperlinks = new ArrayList<>();

        return hyperlinks;
    }

    @Override
    public List<ReflowBean> getReflowBean() {
        return null;
    }

    public synchronized void recycle() {
        if (pageHandle >= 0) {
            pageHandle = -1;
        }
        if (decoder != null) {
            decoder.recycle();
        }
        if (tiffLoader != null) {
            tiffLoader.close();
        }
    }

    @Override
    public boolean isRecycle() {
        return pageHandle == -1;
    }

    @Override
    protected void finalize() throws Throwable {
        recycle();
        super.finalize();
    }
}