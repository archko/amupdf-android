package cn.archko.pdf.controller;

import android.graphics.Color;
import android.view.View;

import cn.archko.pdf.R;
import cn.archko.pdf.core.entity.BookProgress;
import cn.archko.pdf.core.entity.CropMode;
import cn.archko.pdf.viewmodel.DocViewModel;

/**
 * pdf,xps,djvu
 *
 * @author archko
 */
public class PdfPageController extends DefaultPageController {

    public PdfPageController(View view, DocViewModel docViewModel, PageControllerListener controlerListener) {
        super(view, docViewModel, controlerListener);

        ttsButton.setVisibility(View.VISIBLE);
        selectButton.setVisibility(View.VISIBLE);
        penButton.setVisibility(View.VISIBLE);
        reflowButton.setVisibility(View.VISIBLE);
        imageButton.setVisibility(View.GONE);
        autoCropButton.setVisibility(View.VISIBLE);
        outlineButton.setVisibility(View.VISIBLE);
        oriButton.setVisibility(View.VISIBLE);
        columnButton.setVisibility(View.VISIBLE);
        ocrButton.setVisibility(View.VISIBLE);
        aiButton.setVisibility(View.VISIBLE);
        bookmarkButton.setVisibility(View.VISIBLE);
        previewButton.setVisibility(View.VISIBLE);
    }

    public void update(int count, int page, ViewMode viewMode) {
        super.update(count, page);

        showReflow(docViewModel.getReflow());
        showReflowImage(docViewModel.getReflow());

        ttsButton.setVisibility(View.VISIBLE);
        reflowButton.setVisibility(View.VISIBLE);
        imageButton.setVisibility(View.GONE);
        autoCropButton.setVisibility(View.VISIBLE);
        outlineButton.setVisibility(View.VISIBLE);
        ocrButton.setVisibility(View.VISIBLE);

        if (viewMode == ViewMode.REFLOW_SCAN) {
            selectButton.setVisibility(View.GONE);
            penButton.setVisibility(View.GONE);
            oriButton.setVisibility(View.GONE);
            columnButton.setVisibility(View.GONE);
            searchButton.setVisibility(View.GONE);
            aiButton.setVisibility(View.GONE);
            bookmarkButton.setVisibility(View.GONE);
        } else {
            selectButton.setVisibility(View.VISIBLE);
            penButton.setVisibility(View.VISIBLE);
            oriButton.setVisibility(View.VISIBLE);
            columnButton.setVisibility(View.VISIBLE);
            previewButton.setVisibility(View.VISIBLE);
            aiButton.setVisibility(View.VISIBLE);
            bookmarkButton.setVisibility(View.VISIBLE);
        }
    }

    @Override
    public void setReflowButton(int reflow) {
        int cropMode;
        if (reflow == BookProgress.REFLOW_TXT) {
            cropMode = CropMode.NONE;
            reflowButton.setColorFilter(Color.argb(0xFF, 0, 255, 0));
            imageButton.setColorFilter(Color.argb(0xFF, 255, 255, 255));
        } else if (reflow == BookProgress.REFLOW_SCAN) {
            cropMode = CropMode.NONE;
            reflowButton.setColorFilter(Color.argb(0xFF, 0, 255, 0));
            imageButton.setColorFilter(Color.argb(0xFF, 255, 255, 255));
        } else {
            reflowButton.setColorFilter(Color.argb(0xFF, 255, 255, 255));
            imageButton.setColorFilter(Color.argb(0xFF, 255, 255, 255));
            cropMode = docViewModel.getCropMode();
        }
        setCropButton(cropMode);
    }

    private void setCropButton(int cropMode) {
        if (cropMode == CropMode.MANUAL) {
            autoCropButton.setImageResource(R.drawable.ic_manual_crop);
        } else if (cropMode == CropMode.AUTO) {
            autoCropButton.setImageResource(R.drawable.ic_crop);
        } else {
            autoCropButton.setImageResource(R.drawable.ic_no_crop);
        }
    }

    public void showReflow(int reflow) {
        boolean shouldReflow = reflow == BookProgress.REFLOW_TXT;
        if (shouldReflow) {
            reflowButton.setColorFilter(Color.argb(0xFF, 172, 114, 37));
        } else {
            reflowButton.setColorFilter(Color.argb(0xFF, 255, 255, 255));
        }
    }

    public void showReflowImage(int reflow) {
        boolean shouldReflow = reflow == BookProgress.REFLOW_SCAN;
        if (shouldReflow) {
            reflowButton.setColorFilter(Color.argb(0xFF, 172, 114, 37));
            imageButton.setColorFilter(Color.argb(0xFF, 255, 255, 255));
        } else {
            imageButton.setColorFilter(Color.argb(0xFF, 255, 255, 255));
            if (reflow != BookProgress.REFLOW_TXT) {
                reflowButton.setColorFilter(Color.argb(0xFF, 255, 255, 255));
            }
        }
    }
}