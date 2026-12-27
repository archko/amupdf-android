package cn.archko.pdf.controller;

import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.SeekBar;
import android.widget.TextView;

import cn.archko.pdf.R;
import cn.archko.pdf.core.entity.CropMode;
import cn.archko.pdf.core.entity.DrawType;
import cn.archko.pdf.core.entity.PathConfig;
import cn.archko.pdf.core.utils.FileUtils;
import cn.archko.pdf.viewmodel.DocViewModel;
import cn.archko.pdf.widgets.DrawPreviewView;

/**
 * 公用的顶部栏,有公共的按钮与对应的处理事件
 *
 * @author archko
 */
public abstract class DefaultPageController implements IPageController, View.OnClickListener {

    private final static String TAG = "PdfPageController";

    protected View topLayout;
    protected View bottomLayout;
    protected SeekBar mPageSlider;
    protected TextView mPageNumber;

    protected ImageButton ttsButton;
    protected ImageButton selectButton;
    protected ImageButton penButton;
    protected ImageButton autoCropButton;
    protected ImageButton outlineButton;
    protected ImageButton reflowButton;
    protected ImageButton imageButton;
    protected ImageButton oriButton;
    protected ImageButton screenOrientationButton;
    protected ImageButton columnButton;
    protected ImageButton ocrButton;
    protected ImageButton aiButton;
    protected ImageButton bookmarkButton;
    protected ImageButton previewButton;
    //protected TextView pathView;
    protected TextView titleView;
    protected View layoutTitle;
    protected View layoutSearch;
    protected ImageButton searchButton;
    protected ImageButton nextBtn;
    protected ImageButton prevBtn;
    protected ImageButton closeBtn;
    protected ImageButton mBackButton;
    protected int ori = LinearLayout.VERTICAL;
    protected boolean selection = false;
    protected boolean draw = false;
    protected boolean twoColumn = false;
    protected int count = 1;
    protected PageControllerListener controllerListener;
    protected DocViewModel docViewModel;

    // 绘制工具栏相关
    protected View layoutDraw;
    protected DrawPreviewView drawWidthButton;
    protected DrawPreviewView drawTypeButton;
    protected DrawPreviewView drawColorButton;
    protected ImageButton drawUndoButton;
    protected ImageButton drawRedoButton;

    public DefaultPageController(View view, DocViewModel docViewModel, PageControllerListener controlListener) {
        this.controllerListener = controlListener;
        this.docViewModel = docViewModel;

        topLayout = view.findViewById(R.id.top_layout);
        bottomLayout = view.findViewById(R.id.bottom_layout);

        mPageSlider = view.findViewById(R.id.seek_bar);
        mPageNumber = view.findViewById(R.id.page_num);

        ttsButton = view.findViewById(R.id.ttsButton);
        selectButton = view.findViewById(R.id.selectButton);
        penButton = view.findViewById(R.id.penButton);
        autoCropButton = view.findViewById(R.id.autoCropButton);
        outlineButton = view.findViewById(R.id.outlineButton);
        reflowButton = view.findViewById(R.id.reflowButton);
        imageButton = view.findViewById(R.id.imageButton);
        oriButton = view.findViewById(R.id.oriButton);
        screenOrientationButton = view.findViewById(R.id.screenOrientationButton);
        columnButton = view.findViewById(R.id.columnButton);
        ocrButton = view.findViewById(R.id.ocrButton);
        aiButton = view.findViewById(R.id.aiButton);
        bookmarkButton = view.findViewById(R.id.bookmarkButton);
        previewButton = view.findViewById(R.id.previewButton);
        //pathView = view.findViewById(R.id.path);
        titleView = view.findViewById(R.id.title);
        layoutTitle = view.findViewById(R.id.layout_path);
        layoutSearch = view.findViewById(R.id.layout_search);
        layoutDraw = view.findViewById(R.id.layout_draw);
        searchButton = view.findViewById(R.id.searchButton);
        nextBtn = view.findViewById(R.id.nextButton);
        prevBtn = view.findViewById(R.id.prevButton);
        closeBtn = view.findViewById(R.id.closeButton);
        mBackButton = view.findViewById(R.id.back_button);
        drawWidthButton = view.findViewById(R.id.drawWidthButton);
        drawTypeButton = view.findViewById(R.id.drawTypeButton);
        drawColorButton = view.findViewById(R.id.drawColorButton);
        drawUndoButton = view.findViewById(R.id.drawUndoButton);
        drawRedoButton = view.findViewById(R.id.drawRedoButton);

        drawWidthButton.setDrawType(DrawType.LINE);
        drawTypeButton.setDrawType(DrawType.CURVE);
        drawColorButton.setDrawType(DrawType.CIRCLE);

        ttsButton.setOnClickListener(this);
        selectButton.setOnClickListener(this);
        penButton.setOnClickListener(this);
        autoCropButton.setOnClickListener(this);
        outlineButton.setOnClickListener(this);
        reflowButton.setOnClickListener(this);
        imageButton.setOnClickListener(this);
        oriButton.setOnClickListener(this);
        screenOrientationButton.setOnClickListener(this);
        columnButton.setOnClickListener(this);
        mBackButton.setOnClickListener(this);
        ocrButton.setOnClickListener(this);
        aiButton.setOnClickListener(this);
        bookmarkButton.setOnClickListener(this);
        previewButton.setOnClickListener(this);
        nextBtn.setOnClickListener(this);
        prevBtn.setOnClickListener(this);
        closeBtn.setOnClickListener(this);
        searchButton.setOnClickListener(this);
        drawWidthButton.setOnClickListener(this);
        drawTypeButton.setOnClickListener(this);
        drawColorButton.setOnClickListener(this);
        drawUndoButton.setOnClickListener(this);
        drawRedoButton.setOnClickListener(this);
        updateColumn();

        mPageSlider.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onStopTrackingTouch(SeekBar seekBar) {
                gotoPage((seekBar.getProgress()));
            }

            public void onStartTrackingTouch(SeekBar seekBar) {
            }

            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                int index = (progress);
                mPageNumber.setText(String.format("%s / %s", index + 1, count));
            }
        });
    }

    public void update(int count, int page) {
        this.count = count;
        mPageSlider.setMax((count - 1));
        updatePageProgress(page);
    }

    public void updatePageProgress(int index) {
        mPageNumber.setText(String.format("%d / %d", index + 1, count));
        mPageSlider.setProgress(index);
    }

    public void updateTitle(String path) {
        //pathView.setText(FileUtils.getDir((path)));
        titleView.setText(FileUtils.getName(path));
    }

    public void gotoPage(int page) {
        controllerListener.gotoPage(page);
    }

    public void toggleControls() {
        if (bottomLayout.getVisibility() == View.VISIBLE) {
            hide();
        } else {
            show();
        }
    }

    public int getOrientation() {
        return ori;
    }

    public void setOrientation(int ori) {
        this.ori = ori;
    }

    public void updateOrientation() {
        if (ori == LinearLayout.VERTICAL) {
            oriButton.setImageResource(R.drawable.ic_vertical);
        } else {
            oriButton.setImageResource(R.drawable.ic_horizontal);
        }
    }

    public void updateScreenOrientation() {
        if (screenOrientationButton == null) {
            return;
        }
        boolean portrait = topLayout.getResources().getConfiguration().orientation
            == Configuration.ORIENTATION_PORTRAIT;
        screenOrientationButton.setImageResource(
            portrait ? R.drawable.ic_portrait : R.drawable.ic_landscape);
    }

    public void updateSelection() {
        if (selection) {
            selectButton.setColorFilter(Color.argb(0xFF, 0, 255, 0));
        } else {
            selectButton.setColorFilter(Color.argb(0xFF, 255, 255, 255));
        }
    }

    public void updateDraw() {
        if (draw) {
            penButton.setColorFilter(Color.argb(0xFF, 0, 255, 0));
            layoutDraw.setVisibility(View.VISIBLE);
        } else {
            penButton.setColorFilter(Color.argb(0xFF, 255, 255, 255));
            layoutDraw.setVisibility(View.GONE);
        }
    }

    public void updateColumn() {
        if (columnButton == null) {
            return;
        }
        columnButton.setImageResource(twoColumn
                                      ? R.drawable.ic_column_two
                                      : R.drawable.ic_column_one);
        columnButton.setColorFilter(twoColumn
                                    ? Color.argb(0xFF, 0, 255, 0)
                                    : Color.argb(0xFF, 255, 255, 255));
    }

    @Override
    public void setTwoColumn(boolean twoColumn) {
        this.twoColumn = twoColumn;
        updateColumn();
    }

    public void updateUndoRedoButtons(boolean canUndo, boolean canRedo) {
        if (drawUndoButton != null) {
            drawUndoButton.setColorFilter(
                canUndo ? Color.argb(0xFF, 255, 255, 255)
                : Color.argb(0xFF, 128, 128, 128)
            );
        }
        if (drawRedoButton != null) {
            drawRedoButton.setColorFilter(
                canRedo ? Color.argb(0xFF, 255, 255, 255)
                : Color.argb(0xFF, 128, 128, 128)
            );
        }
    }

    public void show() {
        topLayout.setVisibility(View.VISIBLE);
        bottomLayout.setVisibility(View.VISIBLE);
        updateOrientation();
        updateScreenOrientation();
    }

    public void hide() {
        topLayout.setVisibility(View.GONE);
        bottomLayout.setVisibility(View.GONE);
    }

    @Override
    public void onClick(View v) {
        int id = v.getId();
        if (R.id.outlineButton == id) {
            controllerListener.showOutline();
        } else if (R.id.back_button == id) {
            controllerListener.back();
        } else if (R.id.reflowButton == id) {
            // 原来的文本重排入口停用，保留代码；reflowButton 改为触发图片重排
            // controllerListener.toggleReflow();
            controllerListener.toggleReflowImage();
        } else if (R.id.imageButton == id) {
            controllerListener.toggleReflowImage();
        } else if (R.id.autoCropButton == id) {
            showCropMenu();
        } else if (R.id.ttsButton == id) {
            controllerListener.toggleTts();
        } else if (R.id.oriButton == id) {
            if (ori == LinearLayout.VERTICAL) {
                ori = LinearLayout.HORIZONTAL;
            } else {
                ori = LinearLayout.VERTICAL;
            }
            updateOrientation();
            controllerListener.changeOrientation(ori);
        } else if (R.id.screenOrientationButton == id) {
            controllerListener.changeScreenOrientation();
        } else if (R.id.columnButton == id) {
            twoColumn = !twoColumn;
            updateColumn();
            controllerListener.setTwoColumn(twoColumn);
        } else if (R.id.ocrButton == id) {
            controllerListener.ocr();
        } else if (R.id.previewButton == id) {
            controllerListener.preview();
        } else if (R.id.searchButton == id) {
            controllerListener.showSearch();
        } else if (R.id.closeButton == id) {
            layoutSearch.setVisibility(View.GONE);
            layoutTitle.setVisibility(View.VISIBLE);
            controllerListener.clearSearch();
        } else if (R.id.nextButton == id) {
            controllerListener.next("");
        } else if (R.id.prevButton == id) {
            controllerListener.prev("");
        } else if (R.id.selectButton == id) {
            selection = !selection;
            updateSelection();
            if (selection) {
                draw = false;
                updateDraw();
            }
            controllerListener.setSelection(selection);
        } else if (R.id.penButton == id) {
            draw = !draw;
            updateDraw();
            if (draw) {
                selection = false;
                updateSelection();
            }
            controllerListener.setDraw(draw);
        } else if (R.id.aiButton == id) {
            controllerListener.ai();
        } else if (R.id.bookmarkButton == id) {
            controllerListener.bookmark();
        } else if (R.id.drawWidthButton == id) {
            controllerListener.showDrawConfig();
        } else if (R.id.drawTypeButton == id) {
            controllerListener.showDrawConfig();
        } else if (R.id.drawColorButton == id) {
            controllerListener.showDrawConfig();
        } else if (R.id.drawUndoButton == id) {
            controllerListener.undoDraw();
        } else if (R.id.drawRedoButton == id) {
            controllerListener.redoDraw();
        }
    }

    private void showCropMenu() {
        final View contextView = autoCropButton;
        View content = LayoutInflater.from(contextView.getContext())
            .inflate(R.layout.popup_crop_mode, null, false);
        int popupWidth = (int) (172f * contextView.getResources().getDisplayMetrics().density);
        final PopupWindow popup = new PopupWindow(content,
                popupWidth, ViewGroup.LayoutParams.WRAP_CONTENT, true);
        popup.setOutsideTouchable(true);
        popup.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        popup.setElevation(8f * contextView.getResources().getDisplayMetrics().density);

        int current = docViewModel.getCropMode();
        content.findViewById(R.id.crop_check_none)
            .setVisibility(current == CropMode.NONE ? View.VISIBLE : View.INVISIBLE);
        content.findViewById(R.id.crop_check_auto)
            .setVisibility(current == CropMode.AUTO ? View.VISIBLE : View.INVISIBLE);
        content.findViewById(R.id.crop_check_manual)
            .setVisibility(current == CropMode.MANUAL ? View.VISIBLE : View.INVISIBLE);

        content.findViewById(R.id.crop_item_none).setOnClickListener(v -> {
            popup.dismiss();
            controllerListener.onCropModeSelected(CropMode.NONE);
        });
        content.findViewById(R.id.crop_item_auto).setOnClickListener(v -> {
            popup.dismiss();
            controllerListener.onCropModeSelected(CropMode.AUTO);
        });
        content.findViewById(R.id.crop_item_manual).setOnClickListener(v -> {
            popup.dismiss();
            controllerListener.onCropModeSelected(CropMode.MANUAL);
        });
        popup.showAsDropDown(autoCropButton, 0, 0);
    }

    @Override
    public int visibility() {
        return bottomLayout.getVisibility();
    }

    @Override
    public int topVisibility() {
        return topLayout.getVisibility();
    }

    @Override
    public int bottomVisibility() {
        return bottomLayout.getVisibility();
    }

    @Override
    public void showSearch() {
        layoutSearch.setVisibility(View.VISIBLE);
        layoutTitle.setVisibility(View.GONE);
    }
}
