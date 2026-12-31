package com.wangshaojie.libretv;
import android.app.*;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.graphics.Color;
import android.graphics.drawable.*;
import android.os.*;
import android.view.*;
import android.widget.*;
import androidx.media3.common.*;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.datasource.DefaultDataSource;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.exoplayer.source.MediaSource;
import androidx.media3.ui.PlayerView;
import org.json.*;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.*;

/**
 * 播放页。
 *
 * 两端各按各自的使用习惯排版，但共用同一套播放逻辑与同一份代码路径：
 *
 *   手机（爱奇艺 / 腾讯视频那一类）：画面全屏铺满，上下各压一层渐变蒙层。
 *   顶部是标题，底部是进度条 + 一排图标，点屏幕中间呼出/收起，单指左右滑动调进度，
 *   双击画面快进快退。这是「拿手机看视频」的习惯：手指在画面上滑动。
 *
 *   电视（TVBox 那一类）：画面铺满，控制区固定在下方一行，永远不自动隐藏 ——
 *   遥控器用户需要它一直在，因为没有触屏也没有手势。焦点用方向键在图标间移动，
 *   焦点框是一圈明显的描边，和电视上其他应用一致。
 *
 * 关键约束（Android 5.0）：
 *   - 自定义 Button 一律 stateListAnimator=null（Material 抬升动画在 5.0 上会 native abort）
 *   - 不用 View.animate()（WeakReference 目标为空会 abort）
 *   - 可见性判定用 isShown()，不用 getWindowVisibility()
 */
@androidx.media3.common.util.UnstableApi
public final class PlayerActivity extends Activity {
    private ExoPlayer player;private PlayerView video;private Store store;private List<Catalog.Item> items=new ArrayList<>();private int index;
    /** 网页分享页的解析线程：一个就够，解析是按集串行发生的。 */
    private ExecutorService resolver;
    /** 正在解析的分享页地址：防止重试 / onStart 把同一个页面解析两遍。 */
    private Future<?> resolveTask;
    private int playbackGeneration;
    private boolean playbackStarted, triedResolution;
    private Catalog.Item boundItem;
    private String boundMediaId="",boundPlaybackUrl="";
    private ShareResolver.Result boundResolution;
    private int mediaSerial;
    private ExecutorService routeWorker;
    private Probe.Session routeSession;
    private Future<?> routeTask;
    private Dialog routeDialog;
    private int routeGeneration;
    private SwitchTrial trial;
    private String statePlaylistFile;
    /** 从观看记录立即开播时，整部剧的剧集列表还在后台补全（补全后 items 从 1 集变成全集） */
    private boolean seriesPending;
    private ExecutorService seriesWorker;
    private Future<?> seriesTask;
    private static final long ROUTE_LOOKUP_MS=20000,SWITCH_TRIAL_MS=45000;
    private final Runnable lookupTimeout=()->{if(routeTask!=null){cancelRouteLookup();Ui.toast(this,"切源查询超时，保留当前线路");scheduleHidePanel();}};
    private final Runnable trialTimeout=()->{if(trial!=null)rollbackSwitch("目标线路连接超时");};
    private static final class SwitchTrial {
        List<Catalog.Item> oldItems;int oldIndex;
        long oldPosition,oldDuration;boolean oldSeekable,oldAutoplay;
        Catalog.Item target;String oldPlaybackUrl;ShareResolver.Result oldResolution;
        boolean rendered,seekDecided,restarted;long seekPosition;
    }
    private FrameLayout root;private LinearLayout titleBar,panel;private TextView title,status,osd,clock;private SeekBar seek;private Button playButton,prevButton,nextButton,speedButton;
    // 电视端的两行控制区：上行是进度条，下行是按钮。
    // 焦点要在两行之间搬，API 21 上没有 View.setNextFocusUp/Down（那是 API 26 才有的），
    // 所以自己在 dispatchKeyEvent 里搬。
    private LinearLayout tvProgRow,tvButtonRow;private Button titleBack;
    // 电视端按钮行的焦点顺序表（从左到右）。左右键按这张表走，不依赖框架的几何搜索。
    private final List<Button> tvButtons=new ArrayList<>();
    // 播放时长（毫秒）。SeekBar 的刻度是 0~10000，这里存真实时长用来换算
    private long durationMs;
    // 出错时才出现的两个动作键：重试（重新连接这条流）与换线路（退回详情页换一条线路）。
    // 平时藏起来 —— 播放页平时不该摆一排用不上的按钮；但出错的提示文案明确让用户
    // 「按重试」或「点换线路」，所以这两个键必须真的在面板上，不能只在文案里提。
    private Button retryButton,lineButton;
    private long resume;private boolean autoplay=true;private boolean panelOn,titleOn,osdOn,locked,dragging;
    // 手机端全屏态：横屏 + 收起控制面板与标题栏，只剩画面。
    // 电视端恒为 false —— 电视本来就是横屏全屏，没有切换的必要。
    private boolean fullscreen;
    // Live reconnect bookkeeping: -1 means "never tried", recoverCount is the number of
    // consecutive failed reconnects and is reset as soon as the stream plays again.
    private long lastRecoveryAt=-1L;private int recoverCount;private boolean reconnecting,connecting;
    // 缓冲指示：播放中卡顿时画面是静止的，没有提示就会被当成应用死了。
    private View bufferView;private TextView bufferLabel;private boolean buffering;
    /** 上一轮轮询时的播放头位置：用来判断画面是不是真的停住了（见 BufferHint）。 */
    private long lastPosition=-1L;
    /** 加载态持续多久才判定为「缓冲中」——短暂卡顿不提示，提示闪一下更烦。 */
    private static final long BUFFER_HINT_DELAY=800;
    private final Handler ui=new Handler(Looper.getMainLooper());
    // 控制区空闲多久后自动淡出（毫秒）。
    // 电视端比手机端长：遥控器用户是「按一下扫一眼、再决定看多久」，
    // 8 秒足够看清时间码和按钮；太短的话控制区刚出现就被收走，
    // 反而让人以为按键没反应。
    private static final long PANEL_IDLE_MS=4200,TV_PANEL_IDLE_MS=8000;
    private final Runnable hideTitleTask=()->{if(!panelOn)hideTitle();};
    private final Runnable hidePanelTask=()->hidePanel(360);
    private final Runnable hideOsdTask=()->{osdOn=false;Ui.fade(osd,0f,280,()->{if(!osdOn)osd.setVisibility(View.GONE);});};
    private final Runnable tickTask=new Runnable(){@Override public void run(){refreshProgress();ui.postDelayed(this,400);}};
    // 手机端手势：单指横向拖动调进度，拖动时显示目标时间气泡
    private float touchDownX,touchDownY;private long touchDownAt;private boolean scrubbing;private long scrubBase;

    @Override public void onCreate(Bundle b){super.onCreate(b);LibreTvApplication.scene="player";store=new Store(this);if(Ui.tv(this))setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
        try{
            statePlaylistFile=b==null?null:b.getString("statePlaylistFile");
            String file=statePlaylistFile==null?getIntent().getStringExtra("playlistFile"):statePlaylistFile;
            JSONArray a=new JSONArray(file==null?getIntent().getStringExtra("items"):Playback.read(this,file));
            for(int n=0;n<a.length();n++)items.add(Catalog.Item.from(a.getJSONObject(n)));
            index=Math.max(0,Math.min(items.size()-1,b==null?getIntent().getIntExtra("index",0):b.getInt("stateIndex",getIntent().getIntExtra("index",0))));
            if(items.isEmpty())throw new Exception();
            Catalog.Item start=items.get(index);
            seriesPending=b==null?(getIntent().getBooleanExtra("expandSeries",false)&&!start.live&&!start.source.isEmpty()):b.getBoolean("stateSeriesPending",false);
        }catch(Exception e){finish();return;}
        resume=b==null?store.position(items.get(index).url):b.getLong("stateResume",store.position(items.get(index).url));autoplay=b==null||b.getBoolean("stateAutoplay",true);build();setContentView(root);immersive();
        // 缓冲提示靠轮询播放状态（这台设备上的 media3 不派发加载态回调）
        ui.postDelayed(bufferWatch,400);
    }

    private void build(){
        // 播放页保持深色沉浸：根容器用深色版 inset（背景 DARK），视频区域仍是主体
        root=new FrameLayout(this);root.setFocusableInTouchMode(true);Ui.insetDark(this,root);
        // 视频要铺满整块屏幕，所以不把系统栏内边距加到根容器上（insetDark 默认会加），
        // 这里把内边距清零，只保留它的深色背景与沉浸式系统栏设置。
        root.setPadding(0,0,0,0);
        root.setOnApplyWindowInsetsListener((v,insets)->{v.setPadding(0,0,0,0);return insets;});
        // 炭黑底（不是纯黑，纯黑在老电视上边缘会发毛），视频铺满后基本看不见它，
        // 露出来的那几像素缝隙也跟画面融在一起。
        root.setBackground(new android.graphics.drawable.ColorDrawable(0xFF0B0D10));
        video=new PlayerView(this);video.setUseController(false);clearLiftAnimators(video);video.post(()->clearLiftAnimators(video));video.setBackgroundColor(Color.BLACK);video.setFocusable(false);
        video.setOnTouchListener(this::onVideoTouch);
        root.addView(video,new FrameLayout.LayoutParams(-1,-1));

        // 扁平化之后不再有环境光渐变与胶片颗粒：两者都是装饰性图层，
        // 扁平主题只保留画面本身 + 纯色块控制层。
        osd=Ui.text(this,"",16);osd.setGravity(Gravity.CENTER);osd.setBackground(Ui.glass(0xCC12151A,0x26FFFFFF,20));osd.setTextColor(0xFFF2F4F3);osd.setVisibility(View.GONE);
        root.addView(osd,new FrameLayout.LayoutParams(-2,-2,Gravity.CENTER));

        // 缓冲指示层：画面中央的转圈 + 「缓冲中…」。
        //
        // 为什么要有：播放中卡顿时画面是静止的，又没有提示，
        // 用户只会以为应用死了（或者以为电视坏了）—— 这是最容易被当成故障的体验。
        // 主流播放器都会在卡顿时给一个明确的加载提示。
        bufferView=buildBufferView();
        root.addView(bufferView,new FrameLayout.LayoutParams(-2,-2,Gravity.CENTER));
        bufferView.setVisibility(View.GONE);

        // 标题栏：左上角一枚悬浮玻璃胶囊，而不是一整条贴边的横幅。
        titleBar=buildTitleBar();
        FrameLayout.LayoutParams titleLp=new FrameLayout.LayoutParams(-2,-2,Gravity.TOP|Gravity.START);
        titleLp.setMargins(Ui.dp(this,14),Ui.dp(this,14),Ui.dp(this,14),0);
        root.addView(titleBar,titleLp);titleBar.setVisibility(View.GONE);
        // 手机端：切源独立成右上角一块，不挤进标题胶囊；与标题栏同显同隐
        if(!Ui.tv(this)){
            lineButton=routeButton();
            FrameLayout.LayoutParams lineLp=new FrameLayout.LayoutParams(Ui.dp(this,82),Ui.dp(this,46),Gravity.TOP|Gravity.END);
            lineLp.setMargins(0,Ui.dp(this,14),Ui.dp(this,14),0);
            root.addView(lineButton,lineLp);lineButton.setVisibility(View.GONE);updateLineButton(false);
        }

        // 控制区：底部悬浮的玻璃卡片，左右留边、底部留边，不再是贴着屏幕下沿的一条深色横条。
        // 直接把卡片挂在 root 上、用 FrameLayout 的 margin 控制边距 —— 多包一层容器的话，
        // 子节点的 bounds 坐标系会错位（相对父容器而不是相对 root），布局工具读到的位置全是错的。
        panel=buildPanel();
        int side=Ui.dp(this,Ui.tv(this)?56:14);
        FrameLayout.LayoutParams panelLp=new FrameLayout.LayoutParams(-1,-2,Gravity.BOTTOM);
        panelLp.setMargins(side,0,side,Ui.dp(this,Ui.tv(this)?20:14));
        root.addView(panel,panelLp);panel.setVisibility(View.GONE);
    }

    // ================= 顶栏 =================
    /**
     * 缓冲指示层：深色直角块 + 转圈圆环 + 「缓冲中…」。
     *
     * 扁平风：纯色块、无描边、无投影；转圈是「本身就是圆」的地方，圆环保留。
     * 圆环自己画（Ui.RingDrawable）而不是用系统 ProgressBar：
     * 系统那个的颜色跟着系统主题走，老电视上浅色主题会变成一个深色圆盘，
     * 放在深色画面上等于看不见。
     */
    private View buildBufferView(){
        LinearLayout box=new LinearLayout(this);box.setOrientation(LinearLayout.VERTICAL);box.setGravity(Gravity.CENTER);
        box.setBackground(Ui.glass(0xCC12151A,0x26FFFFFF,0));
        int pad=Ui.dp(this,18);box.setPadding(pad,pad,pad,pad);
        View ring=new View(this);
        ring.setBackground(new Ui.RingDrawable(0xFF6FA9A2,Ui.dp(this,4)));
        int size=Ui.dp(this,44);
        box.addView(ring,new LinearLayout.LayoutParams(size,size));
        bufferLabel=Ui.text(this,"缓冲中…",14);bufferLabel.setTextColor(0xFFEDEFF1);
        LinearLayout.LayoutParams labelLp=new LinearLayout.LayoutParams(-2,-2);labelLp.topMargin=Ui.dp(this,10);
        box.addView(bufferLabel,labelLp);
        // 转起来：直接对 View 的 rotation 做动画（不是 View.animate()，API 21 上那套有问题）
        android.animation.ObjectAnimator spin=android.animation.ObjectAnimator.ofFloat(ring,"rotation",0f,360f);
        spin.setDuration(900);spin.setRepeatCount(android.animation.ObjectAnimator.INFINITE);
        spin.setRepeatMode(android.animation.ObjectAnimator.RESTART);spin.start();
        return box;
    }
    /**
     * 顶栏：返回 + 标题。
     *
     * 两端结构一致，只是排版密度不同：
     *   手机 —— 返回箭头 + 标题单行（字号小一点，标题占满剩余宽度）
     *   电视 —— 返回箭头 + 标题（字号大一点，两端留白宽一点）
     *
     * 形态是一枚左上角的深色实色块：扁平化之后不再有半透明、发丝描边与大圆角。
     * 不是一条贴边的横幅 —— 横幅会把画面上沿整条压住，而画面才是主角。
     */
    private LinearLayout buildTitleBar(){
        LinearLayout bar=new LinearLayout(this);bar.setOrientation(LinearLayout.HORIZONTAL);bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackground(Ui.glass(0xB014171C,0x26FFFFFF,22));
        bar.setPadding(Ui.dp(this,6),Ui.dp(this,4),Ui.dp(this,16),Ui.dp(this,4));
        titleBack=darkIcon("back","返回上一页",this::finish);bar.addView(titleBack);
        title=Ui.text(this,"",Ui.tv(this)?17:15);title.setTextColor(0xF2F5F5F7);title.setSingleLine(true);title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        // 胶囊宽度是自适应的，标题必须自己封顶，否则长片名会把胶囊拉成一条横幅
        title.setMaxWidth(Ui.dp(this,Ui.tv(this)?520:Math.max(64,Math.min(200,getResources().getConfiguration().screenWidthDp-206))));
        LinearLayout.LayoutParams titleLp=new LinearLayout.LayoutParams(-2,-2);titleLp.setMargins(Ui.dp(this,8),0,0,0);bar.addView(title,titleLp);
        return bar;
    }

    // ================= 控制区 =================
    /**
     * 底部控制区。
     *
     * 手机（爱奇艺式）：进度条独占一行，下面一行是图标按钮 —— 选集 / 倍速 / 画面比例 / 收藏 / 全屏。
     * 全部是图标 + 下方小字，一行排开，不要横向滚动条。
     *
     * 电视（TVBox 式）：一条横排 —— 上一集 / 播放暂停 / 下一集 在左，进度条居中，
     * 右侧一排功能图标（选集 / 倍速 / 画面 / 收藏）。电视上不自动隐藏控制区，
     * 遥控器随时能按方向键找到东西。
     */
    private LinearLayout buildPanel(){
        LinearLayout box=new LinearLayout(this);box.setOrientation(LinearLayout.VERTICAL);
        // 扁平化的控制条：纯深色实色块，直角、无描边、无投影。
        // 播放页保持深色（视频观看需要沉浸感），但不再有「磨砂玻璃」那一套装饰。
        box.setBackground(Ui.glass(0xB3171A20,0x24FFFFFF,Ui.tv(this)?22:20));
        int pad=Ui.dp(this,Ui.tv(this)?16:14);
        box.setPadding(pad,Ui.dp(this,Ui.tv(this)?12:10),pad,Ui.dp(this,Ui.tv(this)?12:10));
        status=Ui.text(this,"",13);status.setTextColor(0xCCEDEFF1);status.setVisibility(View.GONE);box.addView(status);
        if(Ui.tv(this))buildTvPanel(box);else buildPhonePanel(box);
        return box;
    }

    /** 手机端控制区：进度条一行 + 图标一行。 */
    private void buildPhonePanel(LinearLayout box){
        // 进度条：当前时间在左，总时长在右
        LinearLayout bar=new LinearLayout(this);bar.setOrientation(LinearLayout.HORIZONTAL);bar.setGravity(Gravity.CENTER_VERTICAL);
        clock=Ui.text(this,"00:00",12);clock.setTextColor(0xB3EDEFF1);bar.addView(clock);
        seek=new SeekBar(this);seek.setMax(10000);seek.setProgressDrawable(progressDrawable());seek.setThumb(thumbDrawable());seek.setKeyProgressIncrement(100);
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener(){@Override public void onProgressChanged(SeekBar sb,int value,boolean fromUser){if(fromUser)clock.setText(fmt(toMs(value)));}@Override public void onStartTrackingTouch(SeekBar sb){dragging=true;}@Override public void onStopTrackingTouch(SeekBar sb){dragging=false;if(trial==null&&player!=null&&durationMs>0)player.seekTo(toMs(sb.getProgress()));}});
        LinearLayout.LayoutParams seekLp=new LinearLayout.LayoutParams(0,Ui.dp(this,34),1);seekLp.setMargins(Ui.dp(this,8),0,Ui.dp(this,8),0);bar.addView(seek,seekLp);
        TextView total=Ui.text(this,"00:00",12);total.setTextColor(0x99EDEFF1);bar.addView(total);total.setTag("total");
        box.addView(bar);

        // 图标行：图标 + 小字，纵向排列，宽度均分
        LinearLayout icons=new LinearLayout(this);icons.setOrientation(LinearLayout.HORIZONTAL);icons.setGravity(Gravity.CENTER);
        // 手机端以前没有播放 / 暂停键 —— 画面上单击只是呼出控制面板，
        // 面板里能选集、能倍速、能收藏，唯独不能暂停，非得退出播放页才算停。
        // 放在最左边，和电视端「上一集 / 播放 / 下一集」里的播放键一个位置。
        // 复用 playButton 字段，图标就跟着播放状态自动在「播放 / 暂停」之间换。
        playButton=darkIcon("play","播放",this::togglePlay,42);
        icons.addView(playButton);
        icons.addView(darkIcon("list","选集",this::pickEpisode,42));
        icons.addView(speedControl(42));
        icons.addView(darkIcon("aspect","画面比例",this::pickRatio,42));
        icons.addView(darkIcon("star","收藏",this::toggleFavorite,42));
        icons.addView(darkIcon("fullscreen","全屏",this::toggleFullscreen,42));
        box.addView(icons);
        addErrorActions(box);
    }

    /** A dedicated, labelled switch action is available even during successful VOD. */
    private Button routeButton(){
        Button b=darkIcon("swap","切源 / 线路",this::pickRoute,46);
        b.setTextColor(0xFFF2F4F3);b.setTextSize(12);b.setPadding(Ui.dp(this,4),0,Ui.dp(this,4),0);
        LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(Ui.dp(this,82),Ui.dp(this,46));
        lp.setMargins(Ui.dp(this,3),Ui.dp(this,3),Ui.dp(this,3),Ui.dp(this,3));b.setLayoutParams(lp);
        return b;
    }
    private void addErrorActions(LinearLayout row){
        retryButton=darkIcon("retry","重试",this::prepare);retryButton.setVisibility(View.GONE);row.addView(retryButton);
        if(Ui.tv(this)){lineButton=routeButton();row.addView(lineButton);updateLineButton(false);}
    }
    private void updateLineButton(boolean error){
        if(lineButton==null)return;
        String label=trial!=null?"取消":live()?"换线路":"切源";
        lineButton.setText(label);lineButton.setContentDescription(trial!=null?"取消切源":live()?"换线路":"切源 / 线路");
        if(Ui.tv(this))lineButton.setVisibility(!live()||error?View.VISIBLE:View.GONE);
        else lineButton.setVisibility(titleOn?View.VISIBLE:View.GONE);
    }
    private void showErrorActions(){if(retryButton!=null)retryButton.setVisibility(View.VISIBLE);updateLineButton(true);}
    private void hideErrorActions(){if(retryButton!=null)retryButton.setVisibility(View.GONE);updateLineButton(false);}

    /**
     * 电视端控制区：两行。
     *
     *   上行：当前时间 — 进度条 — 总时长
     *   下行：上一集 / 播放 / 下一集 …… 选集 / 倍速 / 画面 / 收藏
     *
     * 为什么进度条要单独占一行（而不是塞在按钮中间）：
     *   横排时进度条夹在「下一集」和「选集」中间，焦点一旦落到它身上，
     *   左右键就被系统 SeekBar 吃掉 —— 焦点走不到右边的功能键；
     *   而且 SeekBar 改的是自己的刻度，并不会真的 seek 播放器，画面纹丝不动。
     *   这正是「电视上没法快进、也没法选中进度条后面的按钮」的原因。
     *
     * 独立成行之后：上下键在两行之间切换，左右键在进度条上做真正的快进快退
     * （按住连续加速），功能键那一行则一路畅通。
     */
    private void buildTvPanel(LinearLayout box){
        // ——— 上行：进度 ———
        LinearLayout prog=new LinearLayout(this);prog.setOrientation(LinearLayout.HORIZONTAL);prog.setGravity(Gravity.CENTER_VERTICAL);
        tvProgRow=prog;
        clock=Ui.text(this,"00:00",12);clock.setTextColor(0xB3EDEFF1);
        LinearLayout.LayoutParams clockLp=new LinearLayout.LayoutParams(-2,-2);clockLp.setMargins(0,0,Ui.dp(this,8),0);prog.addView(clock,clockLp);
        seek=new SeekBar(this);seek.setMax(10000);seek.setProgressDrawable(progressDrawable());seek.setThumb(thumbDrawable());seek.setKeyProgressIncrement(100);
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener(){@Override public void onProgressChanged(SeekBar sb,int value,boolean fromUser){if(fromUser)clock.setText(fmt(toMs(value)));}@Override public void onStartTrackingTouch(SeekBar sb){dragging=true;}@Override public void onStopTrackingTouch(SeekBar sb){dragging=false;if(trial==null&&player!=null&&durationMs>0)player.seekTo(toMs(sb.getProgress()));}});
        // 进度条在电视上要能拿到焦点（否则遥控器根本没地方调进度）。
        // 电视可能仍处于 touch mode，focusableInTouchMode 不开的话
        // requestFocus 会静默失败 —— 焦点根本搬不过来。
        Ui.focusable(seek,this);
        seek.setOnFocusChangeListener((v,focused)->{
            // ProgressBar 不会把焦点状态同步给 thumb，这里手动换一次，
            // 焦点态的滑块明显更大更亮，电视上一眼能看出焦点在进度条上。
            try{((SeekBar)v).setThumb(thumbDrawable(focused));}catch(Throwable ignore){}
            if(focused)showOsd("← → 快进快退 · ↓ 回到按钮");
        });
        prog.addView(seek,new LinearLayout.LayoutParams(0,Ui.dp(this,30),1));
        TextView total=Ui.text(this,"00:00",12);total.setTextColor(0x99EDEFF1);
        LinearLayout.LayoutParams totalLp=new LinearLayout.LayoutParams(-2,-2);totalLp.setMargins(Ui.dp(this,8),0,0,0);prog.addView(total,totalLp);total.setTag("total");
        box.addView(prog);

        // ——— 下行：按钮 ———
        LinearLayout bar=new LinearLayout(this);bar.setOrientation(LinearLayout.HORIZONTAL);bar.setGravity(Gravity.CENTER_VERTICAL);
        tvButtonRow=bar;
        prevButton=darkIcon("prev","上一集",()->change(-1));bar.addView(prevButton);
        playButton=darkIcon("play","播放",this::togglePlay);bar.addView(playButton);
        nextButton=darkIcon("next","下一集",()->change(1));bar.addView(nextButton);
        // 中间留白：把右边的功能键推到面板右端，和桌面端「控件聚成一组」一个思路
        View spacer=new View(this);bar.addView(spacer,new LinearLayout.LayoutParams(0,1,1));

        // 右侧功能键：只留电视上真正常用的（选集 / 倍速 / 画面 / 收藏），其余收进「更多」弹层
        bar.addView(darkIcon("list","选集",this::pickEpisode));
        bar.addView(speedControl(46));
        bar.addView(darkIcon("aspect","画面比例",this::pickRatio));
        bar.addView(darkIcon("star","收藏",this::toggleFavorite));
        addErrorActions(bar);
        box.addView(bar);

        // 按钮行的左右焦点顺序：自己排一张表，不依赖框架的几何搜索。
        // 框架的搜索在中间插了留白之后表现不稳定（会跳位或者走不出去），
        // 而「焦点卡住走不到后面的按钮」正是这次要修的问题，不能再交给它。
        tvButtons.clear();
        for(int n=0;n<bar.getChildCount();n++){
            View child=bar.getChildAt(n);
            if(child instanceof Button)tvButtons.add((Button)child);
        }
    }

    /** Keep the active speed visible in the compact control, on both phone and TV. */
    private Button speedControl(int sizeDp){
        speedButton=darkIcon("speed","倍速",this::pickSpeed,sizeDp);
        // A numeric label is more useful than an unchanging speedometer icon.
        // Keep the original dimensions so the row stays reachable on smaller phones.
        speedButton.setCompoundDrawables(null,null,null,null);
        speedButton.setBackgroundTintList(null);
        speedButton.setPadding(Ui.dp(this,2),0,Ui.dp(this,2),0);
        speedButton.setTextColor(0xFFF2F4F3);
        speedButton.setTextSize(12);
        speedButton.setSingleLine(true);
        refreshSpeedControl(live());
        return speedButton;
    }

    private void refreshSpeedControl(boolean isLive){
        if(speedButton==null)return;
        String label=PlaybackSpeed.label(PlaybackSpeed.forItem(store.vodPlaybackSpeed(),isLive));
        speedButton.setText(label);
        speedButton.setContentDescription(isLive?"直播固定 "+label:"默认点播倍速 "+label);
    }

    /** All media binding paths (first play, next episode, retry and source switch) use this policy. */
    private void applyPlaybackSpeed(ExoPlayer target,Catalog.Item item){
        target.setPlaybackSpeed(PlaybackSpeed.forItem(store.vodPlaybackSpeed(),item.live));
        refreshSpeedControl(item.live);
    }

    /** 收藏开关：图标点亮 + 文案反馈。 */
    private void toggleFavorite(){if(trial!=null){Ui.toast(this,"请等待切源结果");return;}if(items.isEmpty())return;store.toggleFavorite(items.get(index));Ui.toast(this,store.favorite(items.get(index))?"已收藏":"已取消收藏");}

    /**
     * 深底图标按钮：白色线性图标 + 直角深色底，聚焦时换成青绿实色块。
     *
     * 不能直接套浅色主题的 Ui.focus()／Ui.button —— 那是白卡配深字，
     * 放在深色画面上是一块刺眼的白方块。焦点态换成青绿实色块，
     * 遥控器移动焦点时依然看得出来停在哪。
     */
    /**
     * 清掉视图树里残留的系统抬升动画。
     *
     * media3 的 PlayerView 即使关掉控制器，也会先建出一套控制器布局，里面带两个系统 Button
     * （快进/快退），它们仍挂着 Material 的 stateListAnimator。Android 5.0 上这套动画用
     * WeakReference 持有按钮，按钮被回收后动画帧会拿 null 目标调 setTranslationZ，直接
     * JNI abort 整个进程。我们自己的按钮都在创建时就清掉了，这里把播放器内部的也一并清掉。
     */
    private static void clearLiftAnimators(View view){
        if(Build.VERSION.SDK_INT<21)return;
        if(view.getStateListAnimator()!=null)view.setStateListAnimator(null);
        if(view instanceof ViewGroup){ViewGroup group=(ViewGroup)view;for(int n=0;n<group.getChildCount();n++)clearLiftAnimators(group.getChildAt(n));}
    }
    private Button darkIcon(String key,String label,Runnable run){return darkIcon(key,label,run,46);}

    /**
     * 深底图标按钮（可指定尺寸）。
     *
     * 手机竖屏放不下六个图标时把尺寸调小一档：一行六键 × 52dp = 312dp，
     * 在 360dp 宽的屏幕上只剩 20dp 余量，再多一个键就会挤到边缘。
     * 42dp 的图标在触摸设备上依然够点。
     */
    private Button darkIcon(String key,String label,Runnable run,int sizeDp){
        Button b=new Button(this);
        // 必须紧跟在构造之后清掉抬升动画：Android 5.0 的 setStateListAnimator(null) 只把目标置空、
        // 不取消正在跑的动画，若先改过选中/聚焦等状态再清，会留下目标为空的动画帧，下一帧 native abort。
        if(android.os.Build.VERSION.SDK_INT>=21)b.setStateListAnimator(null);
        b.setAllCaps(false);b.setText("");b.setMinWidth(Ui.dp(this,sizeDp));b.setMinHeight(Ui.dp(this,sizeDp));b.setPadding(Ui.dp(this,12),0,Ui.dp(this,12),0);
        final NavIcon icon=new NavIcon(key,Ui.dp(this,22),0xFFF2F4F3);icon.setBounds(0,0,Ui.dp(this,22),Ui.dp(this,22));
        b.setCompoundDrawables(icon,null,null,null);b.setGravity(Gravity.CENTER);
        b.setBackground(darkState());
        b.setContentDescription(label);Ui.focusable(b,this);b.setOnClickListener(v->run.run());
        // 聚焦底是青绿实色块，图标必须换成白色才看得见；失焦后交回常态白图标
        b.setOnFocusChangeListener((v,focused)->icon.setColor(focused?0xFFFFFFFF:0xFFF2F4F3));
        LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(Ui.dp(this,sizeDp),Ui.dp(this,sizeDp));lp.setMargins(Ui.dp(this,3),Ui.dp(this,3),Ui.dp(this,3),Ui.dp(this,3));b.setLayoutParams(lp);return b;
    }
    /**
     * 深底按钮的背景：常态是略浅于面板的深色块，聚焦时是青绿实色块。
     *
     * 扁平化：直角、无描边、无投影，层次只靠深浅两个色块区分。
     */
    private android.graphics.drawable.Drawable darkState(){
        android.graphics.drawable.StateListDrawable s=new android.graphics.drawable.StateListDrawable();
        s.addState(new int[]{android.R.attr.state_focused},flat(Ui.ACCENT));
        s.addState(new int[]{},flat(0xFF2A2F37));return s;
    }
    /** 回首页：复用栈里的主界面实例，不重建（重建会丢掉当前浏览位置） */
    private void goHome(){Intent intent=new Intent(this,MainActivity.class);intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP|Intent.FLAG_ACTIVITY_SINGLE_TOP);startActivity(intent);finish();}
    /**
     * 进度条：细轨道 + 青绿渐变微光。
     *
     * 必须是 LayerDrawable（见 Ui.progressBar 的说明），并且 SeekBar 的 max 固定用
     * 10000 —— ClipDrawable 按 level/10000 做水平裁剪，而 ProgressBar 会把
     * seekbar 的 progress 直接当作 level 传下去，所以 max 取 10000 裁剪比例才准。
     */
    private Drawable progressDrawable(){
        android.graphics.drawable.ClipDrawable clip=new android.graphics.drawable.ClipDrawable(new Ui.BarDrawable(Ui.ACCENT,Ui.ACCENT_LIGHT,Ui.dp(this,3)),android.view.Gravity.START,android.graphics.drawable.ClipDrawable.HORIZONTAL);
        LayerDrawable l=new LayerDrawable(new Drawable[]{new Ui.TrackDrawable(0x1FFFFFFF,Ui.dp(this,3)),clip});
        l.setId(0,android.R.id.background);l.setId(1,android.R.id.progress);
        return l;
    }
    private Drawable flat(int color){GradientDrawable d=new GradientDrawable();d.setColor(color);return d;}
    // 进度条：青绿进度 + 半透明白轨道，滑块是实心圆点（深底上黑描边会糊成一团）
    // 滑块有焦点态：电视上进度条拿到焦点时必须一眼看得出来，否则用户不知道
    // 「左右键现在是在调进度」而不是「按键没反应」。
    // 注意 ProgressBar 不会把焦点状态刷新给 thumb，所以焦点变化时要手动换一次 thumb。
    private Drawable thumbDrawable(){return thumbDot(Ui.ACCENT_LIGHT,Ui.dp(this,12));}
    private Drawable thumbDrawable(boolean focused){return focused?thumbDot(0xFFFFFFFF,Ui.dp(this,16)):thumbDrawable();}
    /** 滑块：正圆实色块（圆形本身就是形状语义），不再加描边 */
    private Drawable thumbDot(int fill,int size){GradientDrawable d=new GradientDrawable();d.setShape(GradientDrawable.OVAL);d.setColor(fill);d.setSize(size,size);return d;}

    // One player instance is reused for every episode, channel and route. Releasing the
    // player re-creates the vendor MediaCodec, and on older MStar TV firmware that teardown
    // aborts the process (ACodec.cpp CHECK_EQ on OMX_IndexParamAudioMp3), which leaves the
    // television's video path stuck and makes every later video play with sound but no picture.
    private ExoPlayer ensurePlayer(){
        if(player!=null)return player;
        player=new ExoPlayer.Builder(this,new DefaultRenderersFactory(this).setEnableDecoderFallback(true)).build();
        player.setAudioAttributes(new AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(),true);player.setHandleAudioBecomingNoisy(true);
        player.addListener(new Player.Listener(){@Override public void onPlaybackStateChanged(int state){
            // 缓冲提示统一由 bufferWatch 轮询驱动（BufferHint）：
            // 这台设备上 onIsLoadingChanged / STATE_BUFFERING 回调都不一定派发，
            // 靠回调等着就永远等不到 —— 详见 BufferHint 的说明。
            if(!boundMediaCurrent()||player.getPlaybackState()!=state)return;
            if(trial!=null){
                if(state==Player.STATE_READY)tryCommitSwitch();
                else if(state==Player.STATE_ENDED)rollbackSwitch("目标线路未能正常播放");
                return;
            }
            if(state==Player.STATE_READY){connecting=false;locked=false;recoverCount=0;hideErrorActions();endBuffering();setStatus("");scheduleHidePanel();}
            if(state==Player.STATE_ENDED&&index+1<items.size())change(1);}
            @Override public void onRenderedFirstFrame(){if(trial!=null&&boundMediaCurrent()&&boundItem==trial.target){trial.rendered=true;tryCommitSwitch();}}
            @Override public void onIsPlayingChanged(boolean playing){syncPlayIcon(playing);}
            @Override public void onPlayerError(PlaybackException e){if(boundMediaCurrent())handleError(e);}});
        video.setPlayer(player);return player;
    }
    private boolean boundMediaCurrent(){
        if(!playbackStarted||boundItem==null||!stillCurrent(boundItem)||player==null)return false;
        MediaItem media=player.getCurrentMediaItem();
        return media!=null&&boundMediaId.equals(media.mediaId);
    }
    private void releasePlayer(){boundItem=null;boundMediaId="";boundPlaybackUrl="";boundResolution=null;if(player!=null){player.release();player=null;}}
    /** 播放 / 暂停图标跟随播放状态切换。 */
    private void syncPlayIcon(boolean playing){
        if(playButton==null)return;
        NavIcon icon=new NavIcon(playing?"pause":"play",Ui.dp(this,22),0xFFF2F4F3);icon.setBounds(0,0,Ui.dp(this,22),Ui.dp(this,22));
        playButton.setCompoundDrawables(icon,null,null,null);
        playButton.setContentDescription(playing?"暂停":"播放");
    }
    /** 标题行：单集待补全时先不显示「1/1」，免得刚进播放页就闪一下错的集数。 */
    private void updateTitleText(){
        if(title==null||items.isEmpty())return;
        Catalog.Item item=items.get(index);
        title.setText(item.title+((seriesPending&&items.size()==1)?"":" · "+(index+1)+"/"+items.size()));
    }
    /**
     * 后台补全整部剧的剧集列表（从观看记录进入时用）。
     *
     * 先让这一集立刻开播，网络请求在后台做；拿到全集后只替换剧集表与当前集下标，
     * 当前正在播放的 Catalog.Item 对象保留原引用 —— 播放器用对象身份判断「是不是同一集」，
     * 换成新对象会让回调误以为已经切集，把正在播的视频掐掉。
     * 拉不到就保持单集播放，不弹错也不打断。
     */
    private void startSeriesLookup(){
        if(!seriesPending||seriesTask!=null||items.isEmpty())return;
        final Catalog.Item current=items.get(index);
        if(current.live||current.source.isEmpty()){seriesPending=false;return;}
        final String series=Catalog.seriesTitle(current);
        if(seriesWorker==null)seriesWorker=Executors.newSingleThreadExecutor();
        try{
            seriesTask=seriesWorker.submit(()->{
                List<Catalog.Item> episodes=new ArrayList<>();
                try{
                    String id=current.vodId;
                    if(id.isEmpty()){
                        // 老记录没有 vodId：按片名搜一次，挑片名最接近的一部
                        List<Catalog.Item> found=Catalog.search(Net.get(MainActivity.cmsUrl(current.source,"videolist","wd",series)),current.source,current.sourceName);
                        if(found.isEmpty())throw new IOException("没有搜到「"+series+"」");
                        Catalog.Item best=found.get(0);
                        for(Catalog.Item candidate:found)if(Catalog.titleKey(candidate.title).equals(Catalog.titleKey(series))){best=candidate;break;}
                        id=best.vodId;
                    }
                    String json=Net.get(MainActivity.cmsUrl(current.source,"videolist","ids",id));
                    for(List<Catalog.Item> list:Catalog.episodes(json,current.source,current.sourceName).values()){episodes=list;break;}
                }catch(Exception e){android.util.Log.w("LibreTV-Net","resolve episodes failed: "+e.getMessage());}
                final List<Catalog.Item> resolved=episodes;
                ui.post(()->{
                    if(seriesTask!=null)seriesTask=null;
                    if(isFinishing()||isDestroyed()||trial!=null||!seriesPending)return;
                    if(items.size()!=1||items.get(index)!=current)return;
                    seriesPending=false;
                    if(resolved.isEmpty())return;
                    int at=-1;
                    for(int n=0;n<resolved.size();n++)if(resolved.get(n).url.equals(current.url)){at=n;break;}
                    // 地址对不上（源换过播放地址）就退一步按集名匹配，还不行才从第一集开始
                    if(at<0){String episode=Catalog.episodeTitle(current);if(!episode.isEmpty())for(int n=0;n<resolved.size();n++)if(resolved.get(n).title.endsWith(episode)){at=n;break;}}
                    if(at<0)at=0;
                    List<Catalog.Item> merged=new ArrayList<>(resolved);
                    // 当前集保留原对象引用，正在进行的播放不会因身份变化被当成「切集」
                    merged.set(at,current);
                    items=merged;index=at;
                    updateTitleText();
                });
            });
        }catch(RejectedExecutionException e){seriesPending=false;}
    }
    private void prepare(){
        cancelRouteLookup();
        if(trial!=null){rollbackSwitch("已取消切换，重新连接原线路");return;}
        prepareCurrent();
    }
    private void prepareCurrent(){
        if(items.isEmpty()||!playbackStarted)return;
        invalidateResolution();
        triedResolution=false;
        Catalog.Item item=items.get(index);
        // Preserve the original URI and always try it as media first.
        prepareMedia(item,item.url,null);
    }
    private void invalidateResolution(){
        playbackGeneration++;
        if(resolveTask!=null){resolveTask.cancel(true);resolveTask=null;}
    }
    private void prepareMedia(Catalog.Item item,String playbackUrl,ShareResolver.Result resolved){
        if(!playbackStarted||!stillCurrent(item))return;
        endHoldSeek();lastPosition=-1L;
        hideErrorActions();updateTitleText();
        if(prevButton!=null)prevButton.setContentDescription(item.live?"上一台":"上一集");
        if(nextButton!=null)nextButton.setContentDescription(item.live?"下一台":"下一集");
        if(!reconnecting)connecting=true;
        setStatus(trial==null?"正在连接…":"正在试播目标线路，失败会恢复原线路…");
        // Do not forward source credentials to a different host selected by a webpage.
        Map<String,String> headers=new LinkedHashMap<>();
        if(resolved==null)headers.putAll(item.headers);
        else{if(resolved.referer!=null)headers.put("Referer",resolved.referer);headers.put("User-Agent",resolved.userAgent);}
        String ua=headers.remove("User-Agent");
        DefaultHttpDataSource.Factory http=new DefaultHttpDataSource.Factory().setUserAgent(ua==null?"LibreTV-App/1.0 Android":ua)
            .setAllowCrossProtocolRedirects(true).setConnectTimeoutMs(12000).setReadTimeoutMs(20000).setDefaultRequestProperties(headers);
        String mediaId="libretv-"+(++mediaSerial);MediaItem.Builder media=new MediaItem.Builder().setMediaId(mediaId).setUri(playbackUrl);
        String path=playbackUrl.toLowerCase(Locale.ROOT).split("\\?")[0];
        if(resolved!=null||path.endsWith(".m3u8"))media.setMimeType(MimeTypes.APPLICATION_M3U8);
        MediaSource source=new DefaultMediaSourceFactory(new DefaultDataSource.Factory(this,http)).createMediaSource(media.build());
        ExoPlayer p=ensurePlayer();
        boundItem=item;boundMediaId=mediaId;boundPlaybackUrl=playbackUrl;boundResolution=resolved;
        // A trial must not autoplay before compatible duration/seekability and the
        // first usable frame can be checked. Do not overwrite its viewing history.
        SwitchTrial preparing=trial;
        p.setPlayWhenReady(preparing==null&&autoplay);
        applyPlaybackSpeed(p,item);
        p.setMediaSource(source);p.prepare();
        // A player callback can synchronously roll back while prepare() is on the
        // stack. Do not let that obsolete invocation write candidate history.
        if(!boundMediaId.equals(mediaId)||!stillCurrent(item))return;
        if(preparing==null&&!item.live&&resume>0)p.seekTo(resume);
        video.setKeepScreenOn(true);if(preparing==null)store.remember(item,resume);
        if(!Ui.tv(this))root.requestFocus();
        if(!reconnecting)showPanel(false);
        logFocus("prepare");
    }
    private void resolveThenPrepare(Catalog.Item item){
        triedResolution=true;
        final int request=++playbackGeneration;
        final String address=item.url;
        // Retain the player instance for old TV codec compatibility, but detach its old media.
        boundItem=null;boundMediaId="";
        if(player!=null){player.stop();player.clearMediaItems();}
        setStatus("正在解析网页线路…");connecting=true;showPanel(false);
        if(resolver==null)resolver=Executors.newSingleThreadExecutor();
        try{
            resolveTask=resolver.submit(()->{
                ShareResolver.Result parsed;
                try{parsed=ShareResolver.resolve(address);}
                catch(Exception e){parsed=ShareResolver.fail(e.getClass().getSimpleName());}
                final ShareResolver.Result result=parsed;
                ui.post(()->{
                    if(!playbackStarted||request!=playbackGeneration||isFinishing()||isDestroyed()||!stillCurrent(item))return;
                    resolveTask=null;
                    if(result.ok())prepareMedia(item,result.url,result);
                    else{
                        if(trial!=null){rollbackSwitch("目标网页线路解析失败");return;}
                        connecting=false;
                        setStatus("无法解析这条线路："+result.error+"。可重试或切源。");
                        showErrorActions();showPanel(true);endBuffering();
                    }
                });
            });
        }catch(RejectedExecutionException e){
            if(trial!=null){rollbackSwitch("目标线路解析已停止");return;}
            connecting=false;setStatus("解析线程已关闭，请返回后重试");showErrorActions();
        }
    }
    private boolean stillCurrent(Catalog.Item item){
        return index>=0&&index<items.size()&&items.get(index)==item;
    }
    private boolean decodeFailure(PlaybackException e){int code=e.errorCode;return code==PlaybackException.ERROR_CODE_DECODING_FAILED||code==PlaybackException.ERROR_CODE_DECODER_INIT_FAILED||code==PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED||code==PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES;}
    private void handleError(PlaybackException e){
        if(!playbackStarted||boundItem==null||!stillCurrent(boundItem))return;
        int code=e.errorCode;
        if(!triedResolution&&!boundItem.live&&ShareResolver.maybePage(boundItem.url)
            &&(code==PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED
                ||code==PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED
                ||code==PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS)){
            resolveThenPrepare(boundItem);return;
        }
        if(trial!=null){rollbackSwitch("目标线路播放失败："+e.getErrorCodeName());return;}
        android.util.Log.w("LibreTV-Player","Playback error "+e.getErrorCodeName()+" ("+code+") live="+live()+" recoveries="+recoverCount);
        // A live stream that falls behind the sliding live window is not a real failure: the
        // stream itself is fine, the player just has to join the live edge again. Reconnect
        // at most three times in a row and never faster than every 20 seconds, so a dead
        // channel can never turn into an endless reconnect loop.
        if(live()&&liveRecoverable(code)&&recoverCount<3&&(lastRecoveryAt<0||SystemClock.uptimeMillis()-lastRecoveryAt>20000)){
            lastRecoveryAt=SystemClock.uptimeMillis();recoverCount++;recoverLive();return;
        }
        if(decodeFailure(e))setStatus("本机硬件解码器无法处理这条视频（可能是清晰度过高或编码不兼容）。可按「重试」再试一次，或点「切源」换一条线路 / 选择更低清晰度的源；若电视上所有视频都只有声音没有画面，需要重启电视。");
        else if(code==PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED)setStatus("当前地址未识别为视频，可能是网页播放线路。点「切源」选择 m3u8 / MP4 线路。");
        else if(liveRecoverable(code))setStatus("直播流落后于直播窗口，可按「重试」重新接入直播；也可以点「换线路」换一个频道。");
        else setStatus("播放失败："+e.getErrorCodeName()+"。可点「切源」尝试其他线路，或按「重试」重新连接。");
        connecting=false;showErrorActions();showPanel(true);endBuffering();
    }
    private boolean live(){return !items.isEmpty()&&items.get(index).live;}
    private static boolean liveRecoverable(int code){return code==PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW||code==PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED||code==PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT||code==PlaybackException.ERROR_CODE_IO_UNSPECIFIED||code==PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS;}
    // Reconnect to the live edge: the same code path as the retry button, so the player
    // instance is reused and the vendor decoder is never torn down. The title bar stays
    // hidden, a short hint in the middle of the picture is enough.
    private void recoverLive(){
        if(player==null||items.isEmpty())return;
        reconnecting=true;
        showOsd("正在重新接入直播…");
        prepare();
        reconnecting=false;
    }
    private void setStatus(String text){status.setText(text);status.setVisibility(text==null||text.isEmpty()?View.GONE:View.VISIBLE);}

    /**
     * 缓冲提示的状态机见 {@link BufferHint}，这里只负责按它的动作显示 / 隐藏转圈。
     *
     * 简短卡顿（几百毫秒）不提示 —— 提示闪一下比不提示更烦；
     * 持续超过 800ms 才判定为「缓冲中」，给画面中央的转圈 + 文案，
     * 同时把控制区留着不淡出（画面停住的时候，面板也消失会让人更慌）。
     */
    private final BufferHint bufferHint = new BufferHint(BUFFER_HINT_DELAY);

    /**
     * 主动盯着播放状态，不等播放器派发回调。
     *
     * 实测这台设备上的 media3 不会派发 onIsLoadingChanged，
     * onPlaybackStateChanged 也未必带 BUFFERING —— 靠回调等着就永远等不到。
     * 所以每 400ms 自己问一次播放器现在什么状态，交给 BufferHint 判断该不该亮转圈。
     *
     * 判据是「画面停没停」（播放头走没走），不是 player.isLoading()：
     * 后者表示「正在取数据」，正常播放时它一直是真，照它判就会在画面好好放着的时候
     * 弹出「缓冲中」。详见 {@link BufferHint}。
     */
    private final Runnable bufferWatch = new Runnable() {
        @Override public void run() {
            if (player != null && !locked) {
                int state = Player.STATE_IDLE;
                boolean shouldAdvance = false;
                boolean advancing = true;
                try {
                    state = player.getPlaybackState();
                    long position = player.getCurrentPosition();
                    advancing = lastPosition < 0L || position != lastPosition;
                    lastPosition = position;
                    // 画面该往前走的前提：用户要播，而且没被系统压制
                    // （来电、音频焦点丢失、被别的应用抢走音频输出）。
                    shouldAdvance = player.getPlayWhenReady()
                            && player.getPlaybackSuppressionReason() == Player.PLAYBACK_SUPPRESSION_REASON_NONE;
                } catch (Throwable ignore) {
                }
                int action = bufferHint.update(state, shouldAdvance, advancing, SystemClock.uptimeMillis());
                if (action == BufferHint.SHOW) showBufferHint();
                else if (action == BufferHint.HIDE) hideBufferHint();
            }
            ui.postDelayed(this, 400);
        }
    };

    /** 亮转圈：画面中央一块深色底 + 转圈圆环 + 文案。 */
    private void showBufferHint() {
        buffering = true;
        // 「正在连接」和「缓冲中」都要有中央转圈：
        // 画面停在黑屏上、又没有提示，用户只会以为应用死了或者电视坏了。
        // 这两种状态都会让画面静止，区别只在文案上。
        if (bufferLabel != null) bufferLabel.setText(connecting ? "正在连接…" : "缓冲中…");
        if (bufferView != null) bufferView.setVisibility(View.VISIBLE);
        if (!connecting) setStatus("缓冲中…");
        android.util.Log.i("LibreTV-Player", "buffer-hint shown connecting=" + connecting);
        // 缓冲时控制区不淡出：画面停住的时候，面板也消失会让人更慌。
        scheduleHidePanel();
    }

    /** 收掉转圈与提示，面板回到正常淡出节奏。 */
    private void hideBufferHint() {
        buffering = false;
        if (bufferView != null) bufferView.setVisibility(View.GONE);
        if (!locked && !connecting) setStatus("");
    }

    /** 缓冲结束：收掉转圈与提示，面板回到正常淡出节奏。 */
    private void endBuffering() {
        buffering = false;
        bufferHint.reset();
        if (bufferView != null) bufferView.setVisibility(View.GONE);
        if (!locked && !connecting) setStatus("");
    }

    private void showTitle(){
        if(titleOn&&titleVisible())return;
        titleOn=true;titleBar.setAlpha(0f);titleBar.setVisibility(View.VISIBLE);Ui.fade(titleBar,1f,220,null);
        if(!Ui.tv(this)&&lineButton!=null){lineButton.setAlpha(0f);lineButton.setVisibility(View.VISIBLE);Ui.fade(lineButton,1f,220,null);}
        ui.removeCallbacks(hideTitleTask);ui.postDelayed(hideTitleTask,2800);
    }
    private void hideTitle(){
        // 焦点停在返回键（或手机端右上角切源键）上时不收标题栏，
        // 否则带焦点的控件被整个摘掉，焦点当场变空。
        if((titleBack!=null&&titleBack.hasFocus())||(!Ui.tv(this)&&lineButton!=null&&lineButton.hasFocus())){ui.removeCallbacks(hideTitleTask);ui.postDelayed(hideTitleTask,1200);return;}
        if(!titleOn)return;titleOn=false;ui.removeCallbacks(hideTitleTask);
        Ui.fade(titleBar,0f,220,()->{if(titleOn)return;titleBar.setVisibility(View.GONE);titleBar.setAlpha(1f);});
        if(!Ui.tv(this)&&lineButton!=null)Ui.fade(lineButton,0f,220,()->{if(titleOn)return;lineButton.setVisibility(View.GONE);lineButton.setAlpha(1f);});
    }
    private void showPanel(boolean lock){
        // 状态位与实际可见性必须一致：只要面板已经不可见了，就重新弹一次，
        // 否则一次失败的显示会让 panelOn 永远停在 true，之后所有按键都被挡住。
        if(panelOn&&panel.getVisibility()==View.VISIBLE&&panel.getAlpha()>0f){
            if(lock){locked=true;ui.removeCallbacks(hidePanelTask);}
            // 面板本来就在（比如切集时），但焦点可能停在别的地方 ——
            // 切集后要把焦点交回进度条，用户才能直接按左右键。
            focusTvSeek();
            scheduleHidePanel();
            return;
        }
        panelOn=true;locked=lock;panel.setAlpha(0f);panel.setVisibility(View.VISIBLE);Ui.fade(panel,1f,220,null);
        showTitle();ui.removeCallbacks(tickTask);ui.postDelayed(tickTask,300);refreshProgress();
        scheduleHidePanel();
        // 电视端初始焦点落在进度条上：
        // 一进播放页就能直接按左右键快进快退，不用先按 UP 去找进度条。
        // 这是遥控器上最常用的操作 —— 错过了这一下，用户就得先翻两下方向键。
        focusTvSeek();
    }
    /**
     * 排「空闲自动隐藏控制区」的定时器。
     *
     * 手机端 4.2 秒、电视端 8 秒：
     *   电视用遥控器，用户是「先按一下看看、再决定看多久」，8 秒足够扫一眼；
     *   太短的话控制区刚出现就被收走，反而让人以为按键没反应。
     *
     * connecting（还在连流）和 locked（错误态，等用户按「重试」）期间不排 ——
     * 这两种时候控制区必须留着。
     */
    private void scheduleHidePanel(){
        ui.removeCallbacks(hidePanelTask);
        if(locked||connecting||buffering||routeDialog!=null||trial!=null)return;
        ui.postDelayed(hidePanelTask,Ui.tv(this)?tvPanelIdleMs():PANEL_IDLE_MS);
    }
    /**
     * 电视端：控制区该多久后淡出。
     *
     * 焦点还在按钮行上时，说明用户正在挑按钮（上一集 / 选集 / 倍速…），
     * 这时候把它收走会打断操作 —— 给他更长的缓冲。
     * 焦点在进度条上或者已经离开控制区，就是「看一眼就走」，用标准时长。
     */
    private long tvPanelIdleMs(){
        View f=focused();
        if(f!=null&&tvButtonRow!=null&&isDescendantOf(f,tvButtonRow))return TV_PANEL_IDLE_MS*2;
        return TV_PANEL_IDLE_MS;
    }
    /** 电视端：把焦点交给进度条（遥控器最常用的操作是调进度，不是按暂停）。 */
    private void focusTvSeek(){
        if(!Ui.tv(this)||seek==null)return;
        // 长按加速期间不要反复弹这条提示（面板被唤回时会走这里）
        if(requestTvFocus(seek)){if(holdDir==0)showOsd("← → 快进快退 · ↓ 回到按钮");logFocus("seek");return;}
        // 进度条拿不到焦点就退到播放键 —— 焦点绝不能空着。
        // 空焦点会让所有方向键都落空：moveButtonFocus 找不到起点就返回 false，
        // moveFocusUp/Down 也直接返回 false，最后交给框架的默认焦点搜索，
        // 在这套两行面板的布局里它多半什么也找不到 —— 用户看到的就是「按什么都没反应」，
        // 只能靠返回键收起控制区再唤出，焦点才回来。
        if(requestTvFocus(playButton)){logFocus("play");return;}
        // 刚把面板从 GONE 切回 VISIBLE 时，进度条可能还没完成布局，
        // 这时候 requestFocus 会失败 —— 补一次延迟请求，焦点才真的落上去。
        ui.post(()->{if(!requestTvFocus(seek))requestTvFocus(playButton);logFocus("retry");});
    }
    /**
     * 焦点状态日志。
     *
     * 焦点一旦空掉，从代码上很难看出它是在哪一步丢的 —— 现场只有一次。
     * 这行日志能在电视上用 adb logcat -s LibreTV-Player 直接还原：
     * 哪个环节之后 focused() 变成了 null。
     */
    private void logFocus(String where){
        View f=focused();
        String who=f==null?"null":f.getClass().getSimpleName()+(f.getContentDescription()==null?"":("["+f.getContentDescription()+"]"));
        android.util.Log.i("LibreTV-Player","focus@"+where+"="+who);
    }
    /**
     * 请求焦点，并确认真的拿到了。
     *
     * 直接调 View.requestFocus() 是不够的：它在失败时只返回 false，
     * 调用点很容易忽略掉「焦点其实没抢到」这件事，于是焦点就悄悄空了。
     */
    private boolean requestTvFocus(View v){
        if(v==null)return false;
        try{if(v.requestFocus())return true;}catch(Throwable ignore){}
        return false;
    }
    private void hidePanel(){hidePanel(220);}
    private void hidePanel(int duration){
        // 这里不能用 connecting 当拦截条件：直播源连不上时 connecting 会一直停在 true，
        // 面板就再也收不起来，返回键被吞掉，用户被困在播放页里。
        // 自动隐藏的时机本来就已经由 showPanel 里的「connecting 时不排 hidePanelTask」控制，
        // 这里只管「被显式要求收起」，一律照做。
        if(!panelOn)return;panelOn=false;locked=false;ui.removeCallbacks(hidePanelTask);ui.removeCallbacks(tickTask);
        // 焦点还留在控制区里（进度条 / 按钮）的话，先把它挪到根容器。
        // 不挪的话，面板淡出后 setVisibility(GONE) 会把带焦点的视图整个摘掉，
        // 焦点当场变成空 —— 之后所有方向键都失灵，用户只能按返回再唤出才恢复。
        View f=focused();
        if(f!=null&&panel!=null&&isDescendantOf(f,panel)){try{root.requestFocus();}catch(Throwable ignore){}}
        Ui.fade(panel,0f,duration,()->{if(panelOn)return;panel.setVisibility(View.GONE);panel.setAlpha(1f);if(root.isShown())root.requestFocus();});
        hideTitle();
    }
    private void togglePanel(){if(panelVisible())hidePanel();else showPanel(false);}
    /**
     * 面板是否真的在屏幕上。
     *
     * 状态位（panelOn/titleOn）必须和实际可见性一致，否则一次失败的显示会让
     * panelOn 永远停在 true，之后所有按键都被挡住。
     * 判断用「可见 + 不透明」，不用 getWindowVisibility() —— 刚 setVisibility(VISIBLE)
     * 的那一帧窗口还没完成绘制，用窗口可见性会把正在显示的面板误判成隐藏。
     */
    private boolean panelVisible(){return panel.getVisibility()==View.VISIBLE&&panel.getAlpha()>0f;}
    /** 标题条是否真的在屏幕上：可见 + 不透明（不用 getWindowVisibility 那一套）。 */
    private boolean titleVisible(){return titleBar.getVisibility()==View.VISIBLE&&titleBar.getAlpha()>0f;}
    private void showOsd(String text){osdOn=true;osd.setText(text);osd.setVisibility(View.VISIBLE);osd.setAlpha(1f);ui.removeCallbacks(hideOsdTask);ui.postDelayed(hideOsdTask,1500);}
    private void refreshProgress(){
        if(player==null)return;long d=player.getDuration(),p=player.getCurrentPosition();
        durationMs=d>0?d:0;
        // SeekBar 刻度固定 0~10000（ClipDrawable 按 level/10000 裁剪），这里换算成毫秒比例
        if(!dragging){seek.setProgress(d>0?(int)Math.max(0,Math.min(10000L,p*10000L/d)):0);clock.setText(fmt(p));setTotal(d);}
    }
    /** SeekBar 刻度（0~10000）换算回毫秒。 */
    private long toMs(int value){return durationMs>0?Math.max(0,Math.min(durationMs,value*durationMs/10000L)):0L;}
    /** 总时长文本：跟在进度条右端的那一个。 */
    private void setTotal(long d){TextView total=findTotal();if(total!=null)total.setText(fmt(d));}
    private TextView findTotal(){if(panel==null)return null;for(int n=0;n<panel.getChildCount();n++){View child=panel.getChildAt(n);if(child instanceof LinearLayout)for(int k=0;k<((LinearLayout)child).getChildCount();k++){View v=((LinearLayout)child).getChildAt(k);if("total".equals(v.getTag()))return (TextView)v;}}return null;}
    private void togglePlay(){endHoldSeek();if(trial!=null){trial.oldAutoplay=!trial.oldAutoplay;showOsd(trial.oldAutoplay?"试播成功后继续播放":"试播成功后保持暂停");return;}if(player!=null)player.setPlayWhenReady(!player.getPlayWhenReady());}

    // ================= 手机端手势 =================
    /**
     * 画面上的触摸手势。
     *
     * 手机上看视频的习惯是「手指直接在画面上操作」：
     *   - 点一下画面：呼出 / 收起控制层（全屏态下改为退出全屏）
     *   - 双击：快退 / 快进 10 秒（双击在手机上比拖进度条顺手得多）
     *   - 横向拖动：连续调进度，拖动时屏幕上显示目标时间
     *
     * 电视上不启用这套手势 —— 电视是遥控器，没有触屏，留着只会误触发。
     */
    private boolean onVideoTouch(View v,MotionEvent e){
        if(Ui.tv(this)){if(e.getAction()==MotionEvent.ACTION_UP)togglePanel();return true;}
        switch(e.getAction()){
            case MotionEvent.ACTION_DOWN:
                touchDownX=e.getX();touchDownY=e.getY();touchDownAt=SystemClock.uptimeMillis();scrubbing=false;return true;
            case MotionEvent.ACTION_MOVE:{
                float dx=e.getX()-touchDownX,dy=e.getY()-touchDownY;
                // 只有明显的横向拖动才当作调进度：竖向拖动多半是误触
                if(trial==null&&!scrubbing&&Math.abs(dx)>Ui.dp(this,24)&&Math.abs(dx)>Math.abs(dy)*1.5f){
                    scrubbing=true;scrubBase=player==null?0:player.getCurrentPosition();
                    showPanel(false);
                }
                if(scrubbing){
                    long d=player==null?0:player.getDuration();
                    long target=d>0?scrubBase+(long)(dx*durationScale(d)):scrubBase;
                    if(d>0)target=Math.max(0,Math.min(d,target));
                    clock.setText(fmt(target));
                    showOsd(fmt(target)+" / "+fmt(d));
                }
                return true;}
            case MotionEvent.ACTION_UP:{
                long now=SystemClock.uptimeMillis();
                if(scrubbing){
                    scrubbing=false;
                    long d=player==null?0:player.getDuration();
                    long target=d>0?scrubBase+(long)((e.getX()-touchDownX)*durationScale(d)):scrubBase;
                    if(d>0)target=Math.max(0,Math.min(d,target));
                    if(trial==null&&player!=null)player.seekTo(target);
                    showOsd(fmt(target)+" / "+fmt(d));
                    return true;
                }
                // 双击：左右分屏，左边快退右边快进
                if(now-touchDownAt<260&&Math.abs(e.getY()-touchDownY)<Ui.dp(this,30)){
                    if(lastTapAt>0&&now-lastTapAt<320){
                        lastTapAt=0;
                        boolean right=e.getX()>root.getWidth()/2f;
                        seekBy(right?10000:-10000);
                        return true;
                    }
                    lastTapAt=now;
                    // 单击延后处理：等一等看会不会变成双击
                    ui.postDelayed(()->{if(lastTapAt==now){lastTapAt=0;if(fullscreen)exitFullscreen();else togglePanel();}},320);
                    return true;
                }
                return true;}
            case MotionEvent.ACTION_CANCEL:scrubbing=false;return true;
        }
        return true;
    }
    /** 横向拖动一整屏对应的时长：按进度条可用的宽度折算。 */
    private float durationScale(long duration){float width=Math.max(Ui.dp(this,200),seek.getWidth());return duration/width;}
    private long lastTapAt;

    // ================= 手机端全屏 =================
    /**
     * 全屏 / 退出全屏。
     *
     * 全屏 = 横屏 + 收起控制面板与标题栏，画面铺满整屏，什么都不挡。
     * 退出全屏 = 切回竖屏 + 把面板照旧还回来（不重新呼出，让用户自己点）。
     *
     * Manifest 里声明了 configChanges 含 orientation|screenSize，
     * 所以切方向不会重建 Activity，播放器实例和播放进度都保留着。
     */
    private void toggleFullscreen(){
        if(Ui.tv(this))return;
        if(fullscreen){exitFullscreen();return;}
        fullscreen=true;
        // 先切横屏，等方向稳定后再收面板 —— 反过来的话旋转动画会带着面板一起闪
        setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
        // 面板直接同步收起，不走淡出动画：
        // 旋转过程中动画帧会被打断，半透明的面板会残留在画面上，
        // 而且淡出回调里还有 requestFocus()，在方向切换的中间态调用容易出错。
        collapseChrome();
        showOsd("全屏 · 再点一次画面退出");
    }
    /** 退出全屏：切回竖屏，面板与标题栏恢复到退出前的常态。 */
    private void exitFullscreen(){
        if(!fullscreen)return;
        fullscreen=false;
        setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT);
        // 面板不主动呼出：用户退出全屏后画面干干净净，需要控制条时再点一下屏幕
        collapseChrome();
    }
    /** 同步收起控制面板与标题栏：直接改状态，不走动画，避免旋转时留下残影。 */
    private void collapseChrome(){
        ui.removeCallbacks(hidePanelTask);ui.removeCallbacks(hideTitleTask);
        panelOn=false;locked=false;
        panel.setVisibility(View.GONE);panel.setAlpha(1f);
        titleOn=false;
        titleBar.setVisibility(View.GONE);titleBar.setAlpha(1f);
        if(!Ui.tv(this)&&lineButton!=null){lineButton.setVisibility(View.GONE);lineButton.setAlpha(1f);}
    }
    /**
     * 切回竖屏时系统可能重建 Activity（某些 ROM 不吃 configChanges），
     * 或者用户自己旋转了手机 —— 这两种情况下全屏态必须跟着走，
     * 否则退出全屏后又停在横屏，跟按钮说的「退出全屏」对不上。
     */
    @Override public void onConfigurationChanged(android.content.res.Configuration config){
        super.onConfigurationChanged(config);
        if(Ui.tv(this))return;
        boolean landscape=config.orientation==android.content.res.Configuration.ORIENTATION_LANDSCAPE;
        // 用户手动转屏也算全屏：面板收起来，只留画面
        if(landscape&&!fullscreen){fullscreen=true;collapseChrome();}
        else if(!landscape&&fullscreen){fullscreen=false;collapseChrome();}
    }
    private void seekBy(long ms){if(player==null||trial!=null)return;long d=player.getDuration(),p=player.getCurrentPosition();long t=Math.max(0,p+ms);if(d>0)t=Math.min(t,d);player.seekTo(t);showOsd((ms>0?"快进 ":"快退 ")+(Math.abs(ms)/1000)+" 秒 · "+fmt(t));}
    /**
     * 长按连续快进 / 快退（电视端进度条上按住左右键）。
     *
     * 首次按下走 10 秒，之后**越按越快**：
     *   按住 0~1.5 秒：每 200ms 走 5 秒（25 秒/秒）
     *   按住 1.5~4 秒：每 200ms 走 8 秒（40 秒/秒）
     *   按住 4 秒以上：每 150ms 走 12 秒（80 秒/秒）
     *
     * 以前是恒定的 3 秒/250ms —— 折合 12 秒/秒，跟点按一次的 10 秒几乎没差别。
     * 看上去"在动"，其实并不比点按快：用户想跳过片头片尾，还是得一直按着，
     * 按住三秒也只多走二十几秒。
     *
     * 用自己的定时器而不是系统的按键重复：不同电视 ROM 的重复速率差得很远，
     * 系统重复在某些机器上要么太快（一下跳掉几分钟）要么根本不触发。
     */
    private int holdDir;private long holdSince;private int holdTier;
    private final Runnable holdTask=new Runnable(){@Override public void run(){
        if(holdDir==0)return;
        long held=SystemClock.uptimeMillis()-holdSince;
        // 档位跳变时提示一次，让用户知道「越按越快」已经生效
        int tier=held<1500?2:held<4000?4:8;
        if(tier!=holdTier){holdTier=tier;showOsd("加速 ×"+tier);}
        // 长按期间控制区必须留在屏幕上，两个原因：
        //   1) 控制区一旦被空闲计时隐藏，焦点会跟着面板一起被摘走，
        //      松手那个 ACTION_UP 就再也走不到 endHoldSeek，定时器会一路快进到片尾
        //      （这是实测出来的 bug：按住 8 秒后工具栏消失，松手还在快）；
        //   2) 用户按住快进时本来就要看着进度条在动。
        // 每跳都重排一次空闲计时，计时永远到不了 8 秒 —— 面板就常驻到松手为止，
        // 松手后再按正常节奏淡出。这跟主流播放器（B 站 / 爱奇艺 / YouTube）一致。
        scheduleHidePanel();
        if(panel==null||panel.getVisibility()!=View.VISIBLE)showPanel(false);
        seekQuiet(holdDir*holdStep(held));
        if(holdDir!=0)ui.postDelayed(this,holdInterval(held));
    }};
    private void beginHoldSeek(int dir){if(trial!=null)return;holdDir=dir;holdSince=SystemClock.uptimeMillis();holdTier=0;seekQuiet(dir*10000);ui.removeCallbacks(holdTask);ui.postDelayed(holdTask,200);}
    /**
     * 长按加速的档位（按住时长 → 这一跳走多少毫秒）。
     *
     * 纯计算，抽出来是为了能写单测：这几档数字是「长按比点按快多少」的全部依据，
     * 靠手测遥控器既难稳定复现，也说不清到底快了几倍。
     */
    static int holdStep(long held){return held<1500?5000:held<4000?8000:12000;}
    /** 长按加速的间隔（毫秒）：按住越久，跳得越密。 */
    static long holdInterval(long held){return held<4000?200:150;}
    /**
     * 长按快进顶到片尾时是否该停。
     *
     * 一直往下跳只会把播放位置钉在片尾，画面看着像卡住 —— 该停就停。
     * 留 500ms 的余量，免得差最后一点就判定为到底了。
     */
    static boolean holdReachedEnd(long position,long duration){return duration>0&&position>=duration-500;}
    private void endHoldSeek(){
        if(holdDir==0)return;
        holdDir=0;ui.removeCallbacks(holdTask);
        // 松手后面板回到正常的淡出节奏
        scheduleHidePanel();
        if(player!=null){long d=player.getDuration();showOsd(fmt(player.getCurrentPosition())+(d>0?" / "+fmt(d):""));}
    }
    /** 只 seek，不弹提示 —— 连续快进时每 200ms 弹一次提示会糊满屏幕。 */
    private void seekQuiet(long ms){
        if(player==null||trial!=null)return;
        long d=player.getDuration(),p=player.getCurrentPosition();
        long t=Math.max(0,p+ms);if(d>0)t=Math.min(t,d);
        player.seekTo(t);
        if(clock!=null)clock.setText(fmt(t));
        android.util.Log.i("LibreTV-Player","seek "+(t-p)+"ms -> "+t+"/"+d);
        // 顶到片尾就收手，别一路钉在片尾
        if(holdDir!=0&&holdReachedEnd(t,d))endHoldSeek();
    }
    private static String fmt(long ms){if(ms<0)return "--:--";long s=ms/1000;long h=s/3600,m=(s/60)%60,x=s%60;return h>0?String.format(Locale.getDefault(),"%d:%02d:%02d",h,m,x):String.format(Locale.getDefault(),"%02d:%02d",m,x);}

    // ================= In-player source/route switch =================
    private boolean routeSourceEnabled(String url){return SourceGraph.enabled(store.array("sources"),"vod",url);}
    private void cancelRouteLookup(){
        routeGeneration++;
        ui.removeCallbacks(lookupTimeout);
        Probe.Session session=routeSession;routeSession=null;if(session!=null)session.cancel();
        Future<?> task=routeTask;routeTask=null;if(task!=null)task.cancel(true);
        dismissRouteDialog();
    }
    private void dismissRouteDialog(){
        Dialog dialog=routeDialog;routeDialog=null;
        if(dialog!=null&&dialog.isShowing())dialog.dismiss();
    }
    private void trackRouteDialog(Dialog dialog,boolean loading){
        routeDialog=dialog;ui.removeCallbacks(hidePanelTask);
        if(panelVisible())showTitle();
        dialog.setOnDismissListener(d->{
            if(routeDialog!=dialog)return;
            routeDialog=null;if(loading)cancelRouteLookup();scheduleHidePanel();
        });
    }
    private void pickRoute(){
        if(!playbackStarted||items.isEmpty())return;
        if(live()){finish();return;}
        if(trial!=null){rollbackSwitch("已取消切换");return;}
        if(routeDialog!=null&&routeDialog.isShowing())return;
        cancelRouteLookup();
        final Catalog.Item original=items.get(index);
        final int token=routeGeneration,oldCount=items.size();
        if(RouteSwitch.showName(original).isEmpty()||(oldCount>1&&RouteSwitch.episodeName(original).isEmpty())){
            Ui.message(this,"当前影片缺少足以安全匹配的片名或剧集信息。请返回详情选择线路。");return;
        }
        List<JSONObject> available=SourceGraph.enabled(store.array("sources"),"vod");
        if(available.isEmpty()){Ui.message(this,"没有已启用的点播片源，请在源管理添加或启用片源。");return;}
        String[] names=new String[available.size()];int currentIndex=-1;
        for(int n=0;n<available.size();n++){
            JSONObject source=available.get(n);boolean current=source.optString("url").equals(original.source);
            if(current)currentIndex=n;
            String name=source.optString("name","点播源");
            names[n]=(n+1)+". "+name+(current?"（当前片源）":"");
        }
        Dialog dialog=UiDialog.list(this,"切换片源 · "+RouteSwitch.showName(original),names,currentIndex,n->{
            JSONObject selected=available.get(n);
            // UiDialog.list invokes OnPick before dismissing the chooser.
            ui.post(()->{if(playbackStarted&&token==routeGeneration&&stillCurrent(original))loadRoutes(original,oldCount,selected.optString("url"),selected.optString("name","点播源"));});
        });
        trackRouteDialog(dialog,false);
    }
    private void loadRoutes(Catalog.Item original,int oldCount,String url,String name){
        if(!playbackStarted||!stillCurrent(original)||!routeSourceEnabled(url)){Ui.toast(this,"该源已停用或当前剧集已变化");return;}
        cancelRouteLookup();
        int token=routeGeneration;
        Probe.Session session=new Probe.Session();routeSession=session;
        LinearLayout body=Ui.column(this);body.addView(Ui.label(this,"正在查询同一影片与当前剧集的线路。查询期间保留原播放，关闭即可取消。",14,Ui.MUTED));
        Dialog progress=UiDialog.custom(this,"正在查找可切换线路",body,null,null);trackRouteDialog(progress,true);
        if(routeWorker==null)routeWorker=Executors.newFixedThreadPool(2);
        long deadline=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(ROUTE_LOOKUP_MS);
        try{
            routeTask=routeWorker.submit(()->{
                List<RouteSwitch.Route> routes=null;String failure=null;
                try{routes=RouteSwitch.load(original,oldCount,url,name,address->session.text(address,deadline));}
                catch(Exception e){String message=e.getMessage();failure=message==null||message.contains("://")||message.contains("?")?"无法获取并验证该源的匹配线路":message;}
                finally{session.cancel();}
                final List<RouteSwitch.Route> options=routes;final String problem=failure;
                ui.post(()->{
                    if(!playbackStarted||token!=routeGeneration||isFinishing()||isDestroyed()||!stillCurrent(original))return;
                    routeTask=null;routeSession=null;ui.removeCallbacks(lookupTimeout);dismissRouteDialog();
                    if(problem!=null||options==null||options.isEmpty()||!routeSourceEnabled(url)){
                        String error=problem==null?"该源已停用或没有匹配线路":problem;
                        Ui.message(this,error+"。保留原播放。");scheduleHidePanel();return;
                    }
                    String[] labels=new String[options.size()];int checked=-1;
                    for(int n=0;n<options.size();n++){
                        RouteSwitch.Route option=options.get(n);Catalog.Item episode=option.item();
                        boolean same=episode.source.equals(original.source)&&episode.url.equals(original.url);if(same)checked=n;
                        labels[n]=option.label+(ShareResolver.isMedia(episode.url)?" · 直连":" · 待解析")+" · "+RouteSwitch.episodeName(episode)+(same?"（当前）":"");
                    }
                    Dialog chooser=UiDialog.list(this,"选择同一剧集线路 · "+name,labels,checked,n->
                        ui.post(()->{if(playbackStarted&&token==routeGeneration&&stillCurrent(original))beginRouteSwitch(original,options.get(n));}));
                    trackRouteDialog(chooser,false);
                });
            });
            ui.postDelayed(lookupTimeout,ROUTE_LOOKUP_MS);
        }catch(RejectedExecutionException e){cancelRouteLookup();Ui.message(this,"切源查询已停止，保留原播放");}
    }
    private void beginRouteSwitch(Catalog.Item original,RouteSwitch.Route route){
        if(!playbackStarted||trial!=null||!stillCurrent(original)||!routeSourceEnabled(route.item().source)){
            Ui.toast(this,"片源或当前剧集已变化，请重新选择");return;
        }
        if(original.source.equals(route.item().source)&&original.url.equals(route.item().url)){
            Ui.toast(this,"已经使用该线路");scheduleHidePanel();return;
        }
        cancelRouteLookup();endHoldSeek();dragging=false;scrubbing=false;
        SwitchTrial pending=new SwitchTrial();
        pending.oldItems=new ArrayList<>(items);pending.oldIndex=index;pending.oldPosition=resume;
        pending.oldAutoplay=autoplay;pending.oldDuration=0L;pending.oldSeekable=false;
        if(player!=null&&boundItem==original){
            pending.oldAutoplay=player.getPlayWhenReady();
            long duration=player.getDuration();
            // If the old player failed before producing any usable timeline, do not
            // overwrite the stored position with the failed player's zero position.
            if(duration>0){pending.oldPosition=Math.max(0L,player.getCurrentPosition());pending.oldDuration=duration;pending.oldSeekable=player.isCurrentMediaItemSeekable();}
            pending.oldPlaybackUrl=boundPlaybackUrl;pending.oldResolution=boundResolution;
            if(duration>0)store.remember(original,pending.oldPosition);
        }
        pending.target=route.item();
        trial=pending;items=new ArrayList<>(route.playlist);index=route.index;resume=0L;autoplay=false;
        updateLineButton(false);ui.removeCallbacks(trialTimeout);ui.postDelayed(trialTimeout,SWITCH_TRIAL_MS);
        try{prepareCurrent();}
        catch(Exception e){rollbackSwitch("无法准备目标线路");}
    }
    private void tryCommitSwitch(){
        SwitchTrial pending=trial;
        if(pending==null||!boundMediaCurrent()||boundItem!=pending.target||player.getPlaybackState()!=Player.STATE_READY)return;
        if(!routeSourceEnabled(pending.target.source)){rollbackSwitch("目标片源已停用");return;}
        if(!pending.seekDecided){
            pending.seekPosition=RouteSwitch.compatibleResume(pending.oldPosition,pending.oldDuration,pending.oldSeekable,player.getDuration(),player.isCurrentMediaItemSeekable());
            pending.restarted=pending.oldPosition>0&&pending.seekPosition==0;
            pending.seekDecided=true;
            if(pending.seekPosition>0){
                try{player.seekTo(pending.seekPosition);}catch(Exception e){rollbackSwitch("目标线路无法定位播放进度");return;}
                if(trial!=pending||player.getPlaybackState()!=Player.STATE_READY)return;
            }
        }
        // For video require the first rendered frame, not just an HTTP response or
        // prepared container. True audio-only VOD may commit with a selected audio track.
        Tracks tracks=player.getCurrentTracks();
        if(!pending.rendered&&(tracks.containsType(C.TRACK_TYPE_VIDEO)||!tracks.isTypeSelected(C.TRACK_TYPE_AUDIO)))return;
        trial=null;ui.removeCallbacks(trialTimeout);
        resume=Math.max(0L,player.getCurrentPosition());autoplay=pending.oldAutoplay;
        store.remember(pending.target,resume);
        player.setPlayWhenReady(autoplay);
        connecting=false;locked=false;recoverCount=0;hideErrorActions();endBuffering();setStatus("");
        Ui.toast(this,pending.restarted?"已切换线路；时长或定位能力不兼容，从头播放":"已切换到同一剧集线路");
        scheduleHidePanel();
    }
    /** Restore logical state without issuing a network request (also used onStop). */
    private SwitchTrial restoreTrialState(){
        SwitchTrial pending=trial;if(pending==null)return null;
        trial=null;ui.removeCallbacks(trialTimeout);invalidateResolution();endHoldSeek();endBuffering();
        items=pending.oldItems;index=pending.oldIndex;resume=pending.oldPosition;autoplay=pending.oldAutoplay;boundItem=null;boundMediaId="";
        updateLineButton(false);return pending;
    }
    private void rollbackSwitch(String reason){
        SwitchTrial pending=restoreTrialState();if(pending==null)return;
        Ui.toast(this,reason+"，恢复原线路");
        if(!playbackStarted)return;
        Catalog.Item original=items.get(index);
        // Use the previous successfully resolved URI when present. The new trial
        // used the existing player; rollback also reuses it (old TV codecs).
        try{
            if(pending.oldPlaybackUrl!=null&&!pending.oldPlaybackUrl.isEmpty()){
                // A signed/temporary playback URL may have expired while the target
                // was being tried. Let handleError re-resolve the original page once;
                // resolveThenPrepare marks triedResolution before its bounded attempt.
                triedResolution=false;prepareMedia(original,pending.oldPlaybackUrl,pending.oldResolution);
            }else prepareCurrent();
        }catch(Exception e){
            connecting=false;setStatus("恢复原线路失败，可按「重试」重新连接。");showErrorActions();showPanel(true);
        }
    }

    // 选集 / 倍速 / 画面比例都用自绘弹框：系统 AlertDialog 是 Material 蓝白样式，
    // 和播放页的深色沉浸完全是两套东西，焦点反馈也不统一。
    /** 选集：深色底部弹层（概念图同款），当前集青绿实心，下方带上一集/下一集 */
    private void pickEpisode(){
        cancelRouteLookup();if(trial!=null){rollbackSwitch("已取消切源");return;}
        if(items.isEmpty())return;
        if(items.size()==1){Ui.toast(this,seriesPending?"剧集列表还在加载，请稍候":"当前只有 1 集");return;}
        final Dialog[] holder=new Dialog[1];
        final Button[] current={null};
        boolean tv=Ui.tv(this)||Ui.tablet(this);
        LinearLayout sheet=Ui.column(this);
        sheet.setBackground(Ui.shape(0xFF171A20,0));
        int pad=Ui.dp(this,16);
        sheet.setPadding(pad,Ui.dp(this,14),pad,Ui.dp(this,16));
        LinearLayout head=Ui.row(this);
        TextView title=Ui.label(this,"选集",18,0xFFF2F4F3);title.setTypeface(null,android.graphics.Typeface.BOLD);
        head.addView(title);
        TextView count=Ui.label(this,"共 "+items.size()+" 集",13,0xFF9AA0A6);
        LinearLayout.LayoutParams clp=new LinearLayout.LayoutParams(0,-2,1);clp.setMargins(Ui.dp(this,10),0,0,0);head.addView(count,clp);
        Button close=darkIcon("close","关闭选集",()->{Dialog d=holder[0];if(d!=null)d.dismiss();},40);
        head.addView(close);
        sheet.addView(head);
        sheet.addView(Ui.gap(this,10));
        int columns=tv?6:5;
        LinearLayout grid=Ui.column(this);LinearLayout row=null;
        for(int n=0;n<items.size();n++){
            if(n%columns==0){row=Ui.row(this);row.setGravity(Gravity.START);grid.addView(row);}
            final int at=n;
            Button cell=sheetCell(episodeCellLabel(items.get(n),n),n==index,()->{Dialog d=holder[0];if(d!=null)d.dismiss();chooseEpisode(at);});
            if(n==index)current[0]=cell;
            LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(0,Ui.dp(this,42),1);
            lp.setMargins(Ui.dp(this,3),Ui.dp(this,3),Ui.dp(this,3),Ui.dp(this,3));
            row.addView(cell,lp);
        }
        if(row!=null){
            int rem=items.size()%columns;
            if(rem!=0)for(int n=rem;n<columns;n++)row.addView(new View(this),new LinearLayout.LayoutParams(0,1,1));
        }
        ScrollView scroll=new ScrollView(this);scroll.setClipToPadding(false);scroll.setVerticalScrollBarEnabled(false);
        if(Ui.tv(this)){scroll.setFocusable(false);scroll.setFocusableInTouchMode(false);scroll.setDescendantFocusability(ViewGroup.FOCUS_AFTER_DESCENDANTS);}
        scroll.addView(grid);
        int viewport=Math.round(getResources().getDisplayMetrics().heightPixels*0.5f);
        int estimated=((items.size()+columns-1)/columns)*Ui.dp(this,48)+Ui.dp(this,8);
        sheet.addView(scroll,new LinearLayout.LayoutParams(-1,Math.min(viewport,estimated)));
        sheet.addView(Ui.gap(this,10));
        LinearLayout nav=Ui.row(this);
        LinearLayout.LayoutParams plp=new LinearLayout.LayoutParams(0,Ui.dp(this,44),1);plp.setMargins(Ui.dp(this,3),0,Ui.dp(this,3),0);
        nav.addView(sheetNav("上一集",()->{Dialog d=holder[0];if(d!=null)d.dismiss();change(-1);}),plp);
        LinearLayout.LayoutParams nlp=new LinearLayout.LayoutParams(0,Ui.dp(this,44),1);nlp.setMargins(Ui.dp(this,3),0,Ui.dp(this,3),0);
        nav.addView(sheetNav("下一集",()->{Dialog d=holder[0];if(d!=null)d.dismiss();change(1);}),nlp);
        sheet.addView(nav);
        Dialog dialog=new Dialog(this,0);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setContentView(sheet);
        dialog.setCanceledOnTouchOutside(true);
        Window win=dialog.getWindow();
        if(win!=null){win.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));win.setDimAmount(0.55f);}
        holder[0]=dialog;
        dialog.setOnShowListener(d->{
            Window w=dialog.getWindow();
            if(w==null)return;
            int screenW=getResources().getDisplayMetrics().widthPixels;
            int width=tv?Math.min(screenW-Ui.dp(this,48),Ui.dp(this,760)):screenW;
            w.setLayout(width,ViewGroup.LayoutParams.WRAP_CONTENT);
            w.setGravity(tv?Gravity.BOTTOM|Gravity.CENTER_HORIZONTAL:Gravity.BOTTOM);
        });
        dialog.show();
        if(Ui.tv(this)&&current[0]!=null){final Button target=current[0];target.post(()->{if(holder[0]!=null&&holder[0].isShowing())target.requestFocus();});}
    }
    /** 选集弹层里的一格：常态深灰块、当前集青绿实心、焦点淡青实心 + 深字 */
    private Button sheetCell(String label,boolean active,Runnable action){
        Button b=new Button(this);
        // 必须先清抬升动画再 setSelected：Android 5.0 上动画一旦被状态变化启动，
        // 再调 setStateListAnimator(null) 只会把目标置空、不取消动画，下一帧就拿 null 调 setTranslationZ 崩溃。
        if(Build.VERSION.SDK_INT>=21)b.setStateListAnimator(null);
        b.setText(label);b.setAllCaps(false);b.setTextSize(15);b.setSingleLine(true);b.setEllipsize(android.text.TextUtils.TruncateAt.END);
        b.setPadding(Ui.dp(this,4),0,Ui.dp(this,4),0);b.setMinHeight(Ui.dp(this,42));
        StateListDrawable bg=new StateListDrawable();
        bg.addState(new int[]{android.R.attr.state_focused},Ui.shape(Ui.ACCENT_LIGHT,0));
        bg.addState(new int[]{android.R.attr.state_selected},Ui.shape(Ui.ACCENT,0));
        bg.addState(new int[]{},Ui.shape(0xFF232830,0));
        b.setBackground(bg);
        b.setTextColor(new android.content.res.ColorStateList(new int[][]{{android.R.attr.state_focused},{-android.R.attr.state_focused}},new int[]{Ui.TEXT,active?0xFFFFFFFF:0xFFE8ECEF}));
        b.setSelected(active);b.setContentDescription(label);b.setOnClickListener(v->action.run());
        Ui.focusable(b,this);
        return b;
    }
    /** 选集弹层底部「上一集/下一集」：深灰块，焦点淡青实心 */
    private Button sheetNav(String label,Runnable action){
        Button b=new Button(this);
        if(Build.VERSION.SDK_INT>=21)b.setStateListAnimator(null);
        b.setText(label);b.setAllCaps(false);b.setTextSize(15);b.setPadding(0,0,0,0);b.setMinHeight(Ui.dp(this,44));
        StateListDrawable bg=new StateListDrawable();
        bg.addState(new int[]{android.R.attr.state_focused},Ui.shape(Ui.ACCENT_LIGHT,0));
        bg.addState(new int[]{},Ui.shape(0xFF232830,0));
        b.setBackground(bg);
        b.setTextColor(new android.content.res.ColorStateList(new int[][]{{android.R.attr.state_focused},{-android.R.attr.state_focused}},new int[]{Ui.TEXT,0xFFF2F4F3}));
        b.setContentDescription(label);b.setOnClickListener(v->action.run());
        Ui.focusable(b,this);
        return b;
    }
    /** 集名缩写：第 N 集显示两位数字（01/02…），其余集名保留原文 */
    private static String episodeCellLabel(Catalog.Item item,int position){
        String name=Catalog.episodeTitle(item);
        if(name.isEmpty())name="第"+(position+1)+"集";
        java.util.regex.Matcher m=java.util.regex.Pattern.compile("^第?\\s*(\\d+)\\s*集?$").matcher(name.trim());
        if(m.matches()){
            try{return String.format(java.util.Locale.ROOT,"%02d",Integer.parseInt(m.group(1)));}catch(Exception ignored){return m.group(1);}
        }
        return name;
    }
    private void chooseEpisode(int at){
        if(at<0||at>=items.size())return;
        save();index=at;resume=store.position(items.get(index).url);prepare();
    }
    // Global to this device, only for VOD. Selecting 1.0× resets to normal.
    private void pickSpeed(){
        if(items.isEmpty())return;
        if(live()){Ui.toast(this,"直播固定 1.0×，不改变点播倍速");return;}
        UiDialog.list(this,"默认点播倍速（本机所有点播）",PlaybackSpeed.options(),
            PlaybackSpeed.index(store.vodPlaybackSpeed()),n->{
                if(items.isEmpty()||live())return;
                store.setVodPlaybackSpeed(PlaybackSpeed.fromIndex(n));
                if(player!=null)applyPlaybackSpeed(player,boundItem!=null?boundItem:items.get(index));
                else refreshSpeedControl(false);
            });
    }
    private void pickRatio(){String[] labels={"适应屏幕","填满屏幕","裁切放大"};UiDialog.list(this,"画面显示",labels,-1,n->video.setResizeMode(new int[]{androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT,androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FILL,androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_ZOOM}[n]));}
    private void save(){if(trial==null&&player!=null&&boundItem!=null&&stillCurrent(boundItem)){resume=player.getCurrentPosition();autoplay=player.getPlayWhenReady();store.remember(boundItem,resume);}}
    private void change(int delta){cancelRouteLookup();if(trial!=null){rollbackSwitch("已取消切源，请再次切集");return;}int next=index+delta;if(next<0||next>=items.size()){Ui.toast(this,next>=items.size()&&seriesPending?"剧集列表还在加载，请稍候":"没有更多剧集");return;}save();index=next;resume=store.position(items.get(index).url);autoplay=true;prepare();}
    // Hiding the system bars in an immersive way makes Android 11 and newer raise the
    // "immersive mode confirmation" overlay, which takes the input focus and swallows the
    // next key press. Televisions keep the immersive flags, where no such overlay exists,
    // while phones only hide the status bar and stay edge to edge.
    private void immersive(){
        if(Ui.tv(this))getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE|View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION|View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN|View.SYSTEM_UI_FLAG_FULLSCREEN|View.SYSTEM_UI_FLAG_HIDE_NAVIGATION|View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
        else getWindow().setFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN,WindowManager.LayoutParams.FLAG_FULLSCREEN);
    }
    @Override public void onWindowFocusChanged(boolean has){super.onWindowFocusChanged(has);if(has)immersive();}
    @Override protected void onStart(){super.onStart();playbackStarted=true;ui.removeCallbacks(bufferWatch);ui.postDelayed(bufferWatch,400);if(!items.isEmpty()){prepare();if(seriesPending)startSeriesLookup();}}
    @Override protected void onResume(){super.onResume();}
    @Override protected void onPause(){endHoldSeek();super.onPause();}
    @Override protected void onStop(){playbackStarted=false;cancelRouteLookup();boolean restoring=trial!=null;if(restoring)restoreTrialState();invalidateResolution();endHoldSeek();endBuffering();ui.removeCallbacks(bufferWatch);if(!restoring)save();releasePlayer();if(video!=null)video.setKeepScreenOn(false);super.onStop();}
    /** 触控检测：播放页里点过屏幕（进度条、暂停等）也算「用过触控」，回到首页后不再显示扫码卡片。 */
    @Override public boolean dispatchTouchEvent(MotionEvent ev){LibreTvApplication.noteTouch(this,ev);return super.dispatchTouchEvent(ev);}
    @Override public boolean dispatchKeyEvent(KeyEvent event){
        if(mediaKey(event))return true;
        // 长按快进的「松手」必须无条件收尾。
        //
        // 以前 endHoldSeek 只写在「焦点正好在进度条上」那条分支里，
        // 而控制区被空闲计时隐藏时，面板连同焦点一起被摘掉 ——
        // 这时左右键的 ACTION_UP 走不到那条分支，定时器就一直快进到片尾。
        // 所以：左右键抬起（或者被系统取消）时，不管面板可不可见、焦点在哪，
        // 先把长按停下来。主流播放器也是「松手即停」，不会因为 UI 状态而停不下来。
        int eventAction=event.getAction(),eventCode=event.getKeyCode();
        if(eventAction!=KeyEvent.ACTION_DOWN
                &&(eventCode==KeyEvent.KEYCODE_DPAD_LEFT||eventCode==KeyEvent.KEYCODE_DPAD_RIGHT)
                &&holdDir!=0){
            endHoldSeek();
            return true;
        }
        // 用实际可见性判断，而不是只看 panelOn：
        // 面板若因动画没跑完而停在不可见状态，按键必须仍然能把它唤出来。
        boolean shown=panelVisible();
        if(!shown&&event.getAction()==KeyEvent.ACTION_DOWN){switch(event.getKeyCode()){
            case KeyEvent.KEYCODE_DPAD_CENTER:case KeyEvent.KEYCODE_ENTER:case KeyEvent.KEYCODE_SPACE:togglePlay();return true;
            case KeyEvent.KEYCODE_DPAD_LEFT:case KeyEvent.KEYCODE_DPAD_RIGHT:{
                int dir=event.getKeyCode()==KeyEvent.KEYCODE_DPAD_RIGHT?1:-1;
                if(Ui.tv(this)){
                    // 电视端：先把控制区唤回。
                    // 用户按了快进，就得看得见进度条在动、时间码在跳 ——
                    // 只弹一行提示的话，画面看起来什么都没发生。
                    // 唤回后焦点落在进度条上，按住不放就是连续加速
                    //（松手由下面 ACTION_UP 的分支收尾）。
                    showPanel(false);
                    beginHoldSeek(dir);
                    return true;
                }
                seekBy(dir*10000);return true;
            }
            case KeyEvent.KEYCODE_DPAD_UP:case KeyEvent.KEYCODE_DPAD_DOWN:case KeyEvent.KEYCODE_MENU:showPanel(false);return true;
        }}
        // 电视端：控制区是两行（上行进度条 / 下行按钮），
        // 左右键由焦点系统在各行的按钮之间移动，
        // 上下键负责在「进度条 ↔ 按钮 ↔ 标题栏」之间搬焦点。
        //
        // 这里必须自己搬：View.setNextFocusUp/Down 是 API 26 才有的，
        // 这台电视是 Android 5.0（API 21），用不了。
        if(Ui.tv(this)&&shown){
            // 焦点一旦空掉，所有方向键都会落空：moveButtonFocus 找不到起点就返回 false，
            // moveFocusUp/Down 也直接返回 false，最后交给框架的默认焦点搜索 ——
            // 在这套两行面板的布局里它多半什么也找不到，用户看到的就是「按什么都没反应」。
            // 所以只要发现焦点是空的，先把它抢回进度条，再照常处理这个按键。
            if(focused()==null){logFocus("lost");focusTvSeek();}
            int code=event.getKeyCode();
            boolean down=event.getAction()==KeyEvent.ACTION_DOWN;
            // 任何按键都算「用户还在看」——重置空闲计时，
            // 不然用户正盯着控制区挑按钮，它自己淡出去了。
            if(down&&code!=KeyEvent.KEYCODE_BACK)scheduleHidePanel();
            // 焦点在进度条上时，OK 键报一下当前播放位置。
            // 系统 SeekBar 会把 ENTER 当成「开始拖动」——在这套布局里没有意义
            // （进度条本来就跟着播放位置走），而且会吃掉按键。
            if(code==KeyEvent.KEYCODE_DPAD_CENTER||code==KeyEvent.KEYCODE_ENTER){
                if(focused()==seek){
                    if(!down&&player!=null){
                        long d=player.getDuration();
                        showOsd(fmt(player.getCurrentPosition())+(d>0?" / "+fmt(d):""));
                    }
                    return true;
                }
            }
            // 焦点在进度条上时，左右键 = 真正的快进快退（按住连续加速）。
            // 必须在系统 SeekBar 拿到这个键之前截下来 —— 它只会改自己的刻度，
            // 不会 seek 播放器，而且焦点就再也出不去那一行了。
            if(code==KeyEvent.KEYCODE_DPAD_LEFT||code==KeyEvent.KEYCODE_DPAD_RIGHT){
                if(focused()==seek){
                    int dir=code==KeyEvent.KEYCODE_DPAD_RIGHT?1:-1;
                    if(down){if(event.getRepeatCount()==0)beginHoldSeek(dir);}
                    else endHoldSeek();
                    return true;
                }
                // 焦点在按钮行时，左右键按顺序表走。
                // 框架自带的焦点搜索在这个布局里会跳位（中间有留白），
                // 而且进度条混在按钮中间时会直接把按键吃掉，焦点再也走不出去。
                //
                // 只在 ACTION_DOWN 时移动：一次按键会派发 DOWN 和 UP 两个事件，
                // 两个都移动的话焦点会一次跳两格，中间的按钮就被吞掉了。
                if(down&&moveButtonFocus(code==KeyEvent.KEYCODE_DPAD_RIGHT?1:-1)){scheduleHidePanel();return true;}
                if(down)return true;
            }
            if(down){
                // 焦点搬走之后必须重新排一次空闲计时。
                // 上面那次 scheduleHidePanel() 是按「搬之前」的焦点算的时长：
                // 用户刚从按钮行挪到进度条，本该按 8 秒算，却还挂着按钮行的 16 秒双倍缓冲，
                // 控制区于是迟迟不隐藏，看起来像「自动隐藏坏了」。
                if(code==KeyEvent.KEYCODE_DPAD_UP){if(moveFocusUp()){scheduleHidePanel();return true;}}
                else if(code==KeyEvent.KEYCODE_DPAD_DOWN){if(moveFocusDown()){scheduleHidePanel();return true;}}
            }
            // 上下左右这四个键在本页完全由我们自己处理，
            // UP（松手）事件必须一并吃掉 —— 否则框架会在松手时再搬一次焦点，
            // 表现为「按一次跳两个键」。
            if(code==KeyEvent.KEYCODE_DPAD_LEFT||code==KeyEvent.KEYCODE_DPAD_RIGHT
                    ||code==KeyEvent.KEYCODE_DPAD_UP||code==KeyEvent.KEYCODE_DPAD_DOWN)return true;
        }
        return super.dispatchKeyEvent(event);
    }
    /** 当前获得焦点的控件。 */
    private View focused(){return getCurrentFocus();}
    /**
     * 电视端：按钮行的左右导航。
     *
     * 按 tvButtons 的顺序表走，走到底就停住（不循环，也不跳到别的行）。
     * 焦点不在按钮行上时返回 false，交给别人处理。
     */
    private boolean moveButtonFocus(int dir){
        if(tvButtons.isEmpty())return false;
        View f=focused();
        int idx=-1;
        for(int n=0;n<tvButtons.size();n++)if(tvButtons.get(n)==f){idx=n;break;}
        if(idx<0)return false;
        // 顺着方向找第一个可见的键。「重试」「换线路」平时是隐藏的，
        // 不能让焦点停在它们身上 —— 那样焦点就「消失」了，看起来像是卡住。
        for(int step=1;step<=tvButtons.size();step++){
            int next=idx+dir*step;
            if(next<0||next>=tvButtons.size())break;// 到头了，停在原地
            View target=tvButtons.get(next);
            if(target.getVisibility()!=View.VISIBLE)continue;
            target.requestFocus();
            return true;
        }
        return true;// 到头了：吃掉按键，别让它乱跳
    }
    /**
     * 电视端：焦点往上搬。
     *
     * 进度条 → 标题栏返回键；按钮行 → 进度条。
     * 已经在最上面了就返回 false，交给系统处理（不动）。
     */
    private boolean moveFocusUp(){
        View f=focused();
        if(f==null)return false;
        if(f==seek){
            if(titleBack!=null&&titleVisible()&&titleBack.requestFocus())return true;
            return false;
        }
        if(tvButtonRow!=null&&isDescendantOf(f,tvButtonRow)){
            if(seek!=null&&seek.requestFocus())return true;
        }
        return false;
    }
    /**
     * 电视端：焦点往下搬。
     *
     * 标题栏返回键 → 进度条；进度条 → 按钮行（播放键）。
     */
    private boolean moveFocusDown(){
        View f=focused();
        if(f==null)return false;
        if(f==titleBack){
            if(seek!=null&&seek.requestFocus())return true;
            return false;
        }
        if(f==seek){
            if(playButton!=null&&playButton.requestFocus())return true;
        }
        return false;
    }
    /** 判断 v 是否在某个祖先容器之内（焦点行归属判定）。 */
    private static boolean isDescendantOf(View v,ViewGroup ancestor){View p=v;while(p!=null){if(p==ancestor)return true;p=(p.getParent() instanceof View)?(View)p.getParent():null;}return false;}
    // PlayerView only forwards media keys to the player while its built in controller is
    // enabled. That controller is off here so the immersive screen stays free of chrome, and
    // the same key handling is done by hand instead.
    private boolean mediaKey(KeyEvent event){
        if(player==null)return false;int code=event.getKeyCode();
        if(trial!=null&&isMediaKey(code)){
            if(event.getAction()==KeyEvent.ACTION_DOWN&&event.getRepeatCount()==0){
                if(code==KeyEvent.KEYCODE_MEDIA_PLAY)trial.oldAutoplay=true;
                else if(code==KeyEvent.KEYCODE_MEDIA_PAUSE)trial.oldAutoplay=false;
                else if(code==KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE||code==KeyEvent.KEYCODE_MUSIC)togglePlay();
            }
            return true;
        }
        if(event.getAction()!=KeyEvent.ACTION_DOWN)return isMediaKey(code);
        if(code==KeyEvent.KEYCODE_MEDIA_FAST_FORWARD){player.seekForward();return true;}
        if(code==KeyEvent.KEYCODE_MEDIA_REWIND){player.seekBack();return true;}
        if(event.getRepeatCount()!=0)return true;
        switch(code){
            case KeyEvent.KEYCODE_MUSIC:case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:togglePlay();return true;
            case KeyEvent.KEYCODE_MEDIA_PLAY:player.play();return true;
            case KeyEvent.KEYCODE_MEDIA_PAUSE:player.pause();return true;
            case KeyEvent.KEYCODE_MEDIA_NEXT:if(player.isCommandAvailable(Player.COMMAND_SEEK_TO_NEXT))player.seekToNext();return true;
            case KeyEvent.KEYCODE_MEDIA_PREVIOUS:if(player.isCommandAvailable(Player.COMMAND_SEEK_TO_PREVIOUS))player.seekToPrevious();return true;
        }
        return false;
    }
    private static boolean isMediaKey(int code){return code==KeyEvent.KEYCODE_MUSIC||code==KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE||code==KeyEvent.KEYCODE_MEDIA_PLAY||code==KeyEvent.KEYCODE_MEDIA_PAUSE||code==KeyEvent.KEYCODE_MEDIA_NEXT||code==KeyEvent.KEYCODE_MEDIA_PREVIOUS||code==KeyEvent.KEYCODE_MEDIA_FAST_FORWARD||code==KeyEvent.KEYCODE_MEDIA_REWIND;}
    @Override public boolean onKeyDown(int key,KeyEvent event){
        if(!items.isEmpty()&&items.get(index).live&&(key==KeyEvent.KEYCODE_CHANNEL_UP||key==KeyEvent.KEYCODE_CHANNEL_DOWN)){change(key==KeyEvent.KEYCODE_CHANNEL_UP?1:-1);return true;}
        if(panelVisible()&&key==KeyEvent.KEYCODE_BACK)return true;
        return super.onKeyDown(key,event);
    }
    /**
     * 返回键：全屏时先退全屏，再收起控制面板，最后才退出播放页。
     *
     * 面板收起不能被 connecting 拦住 —— 直播源连不上时 connecting 一直是 true，
     * 面板就永远收不起来，返回键被吞掉，用户会被困在播放页里出不来。
     * 所以这里用「面板是否真的可见」判断，connecting 不参与。
     */
    @Override public boolean onKeyUp(int key,KeyEvent event){if(key==KeyEvent.KEYCODE_BACK){if(fullscreen){exitFullscreen();return true;}if(panelVisible()){hidePanel();return true;}finish();return true;}return super.onKeyUp(key,event);}
    @Override protected void onSaveInstanceState(Bundle out){
        super.onSaveInstanceState(out);
        SwitchTrial pending=trial;
        List<Catalog.Item> savedItems=pending==null?items:pending.oldItems;
        try{
            String file=Playback.storePlaylist(this,savedItems);
            Playback.deletePlaylist(this,statePlaylistFile);
            statePlaylistFile=file;out.putString("statePlaylistFile",file);
        }catch(Exception ignored){}
        out.putInt("stateIndex",pending==null?index:pending.oldIndex);
        out.putLong("stateResume",pending!=null?pending.oldPosition:player!=null&&boundItem!=null?player.getCurrentPosition():resume);
        out.putBoolean("stateAutoplay",pending!=null?pending.oldAutoplay:player!=null&&boundItem!=null?player.getPlayWhenReady():autoplay);
        out.putBoolean("stateSeriesPending",seriesPending);
    }
    @Override protected void onDestroy(){
        cancelRouteLookup();ui.removeCallbacks(trialTimeout);invalidateResolution();
        if(routeWorker!=null){routeWorker.shutdownNow();routeWorker=null;}
        if(seriesWorker!=null){seriesWorker.shutdownNow();seriesWorker=null;}
        if(resolver!=null){resolver.shutdownNow();resolver=null;}
        if(isFinishing()){Playback.deletePlaylist(this,getIntent().getStringExtra("playlistFile"));Playback.deletePlaylist(this,statePlaylistFile);}
        super.onDestroy();
    }
}
