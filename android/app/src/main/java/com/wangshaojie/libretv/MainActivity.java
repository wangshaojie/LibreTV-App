package com.wangshaojie.libretv;

import android.app.*;
import android.content.*;
import android.content.pm.ActivityInfo;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.*;
import android.view.*;
import android.view.inputmethod.EditorInfo;
import android.widget.*;
import org.json.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.io.*;

@androidx.media3.common.util.UnstableApi
public final class MainActivity extends Activity {
    private Store store;
    private String vodGraph="",liveGraph="",discoveryMode="";
    private final Handler graphHandler=new Handler(Looper.getMainLooper());
    private final Runnable sourceGraphRefresh=this::refreshSourceGraph;
    private final SharedPreferences.OnSharedPreferenceChangeListener graphListener=(prefs,key)->{
        if("sources".equals(key)||"preferences".equals(key)){
            graphHandler.removeCallbacks(sourceGraphRefresh);
            graphHandler.post(sourceGraphRefresh);
        }
    };
    private void initSourceGraph(){
        JSONArray sources=store.array("sources");
        vodGraph=SourceGraph.signature(sources,"vod");liveGraph=SourceGraph.signature(sources,"live");
        discoveryMode=SourceGraph.discoverMode(store.object("preferences"));
        store.watch(graphListener);
    }
    private void refreshSourceGraph(){
        if(!foreground||isFinishing()||isDestroyed())return;
        JSONArray sources=store.array("sources");
        String vodNow=SourceGraph.signature(sources,"vod"),liveNow=SourceGraph.signature(sources,"live");
        String modeNow=SourceGraph.discoverMode(store.object("preferences"));
        boolean vodChanged=!vodGraph.equals(vodNow),liveChanged=!liveGraph.equals(liveNow),modeChanged=!discoveryMode.equals(modeNow);
        vodGraph=vodNow;liveGraph=liveNow;discoveryMode=modeNow;
        if(vodChanged||modeChanged){
            if(page.equals("home"))home();
            else if(page.startsWith("catalog:"))browse(catalogType,catalogTag);
            else if(page.equals("vod")&&!vodChanged&&!vodSearchMode)restartDiscovery();
        }
        if(vodChanged&&page.equals("vod")){
            // Don't restart a search with half-typed input, or steal remote/keyboard focus.
            // Clear results from the old graph, leaving the input and explicit Search intact.
            generation++;
            synchronized(tasks){for(Future<?> task:tasks)task.cancel(true);tasks.clear();}
            items.clear();shown.clear();grouped.clear();
            if(vodSearchMode){
                renderVodHeader();refresh();
                if(emptyTitle!=null)emptyTitle.setText("片源已变化，请重新搜索");
                if(emptyHint!=null)emptyHint.setText("输入片名或再次点击搜索");
                status.setText("已启用 "+SourceGraph.enabled(sources,"vod").size()+" 个点播源 · 请重新搜索");
            }else{
                catalogOffset=0;catalogDone=false;catalogLoading=false;
                refresh();updateVodEmpty();loadCatalog(false);resetVodStatus();
            }
        }
        if(liveChanged&&page.equals("live"))live();
    }
    private LinearLayout content;
    private TextView status,emptyTitle,emptyHint;
    private AbsListView list;
    private boolean gridPressed;
    private EditText query;
    /** 当前页搜索框那一条（输入框 + 清除 + 放大镜），焦点快照按整条存 */
    private View searchFieldView;
    /** 当前页搜索框按「搜索」时该干什么 —— 网页上发回来的词直接跑它 */
    private Runnable searchAction;
    /** 搜索框聚焦时浮出的「手机打字」二维码卡片；null 表示没显示 */
    private LinearLayout searchTip;
    /**
     * 「我的」页右上角那张配置二维码。
     *
     * mineQrBox 是它占的槽位，mineTopLeft 是左边「标题 + 统计」那一列：
     * 二维码要撑成跟左列一样高（顶对齐标题、底对齐统计行），只能等布局量完才知道边长，
     * 所以由 fitMineQr 在两列都 layout 过之后再校正一次。
     */
    private LinearLayout mineQrBox;
    private View mineTopLeft;
    private int mineQrFitPass;
    private LinearLayout sourceRow,groupRow;
    private int liveSourceIndex=0;
    private final ExecutorService workers=Executors.newFixedThreadPool(5);
    private final List<Catalog.Item> items=new ArrayList<>(),shown=new ArrayList<>();
    private List<JSONObject> liveSources=new ArrayList<>();
    private int generation=0;
    private String page="live",group="全部分组";
    private Button backButton;
    /** 顶栏：一级页面整条隐藏，二级页面才出现（返回按钮 + 页面名） */
    private LinearLayout headerView;
    private TextView pageTitle;
    private final Map<String,Button> navigation=new LinkedHashMap<>();
    /**
     * 后台任务句柄。
     *
     * 必须线程安全：局域网配置服务的请求线程也会往里塞任务（浏览器上点「添加订阅」
     * 会触发一次同步），而界面线程在同一时刻可能正在遍历它取消旧任务。
     * 没有同步的 ArrayList 在这种交叉下会抛 ArrayIndexOutOfBounds 或
     * ConcurrentModificationException —— 那是直接闪退。
     */
    private final List<Future<?>> tasks=Collections.synchronizedList(new ArrayList<>());
    private final Map<String,List<Catalog.Item>> grouped=new LinkedHashMap<>();
    private JSONObject channelHealth=new JSONObject();
    private boolean onlyAvailable;
    private String catalogType="movie",catalogTag="热门";
    /** 点播页当前展示的是全源搜索结果（true）还是发现片单（false） */
    private boolean vodSearchMode=false;
    /** 点播页的顶部切换区（页签/标签片 或 搜索结果栏）与最近搜索条 */
    private LinearLayout vodHeader,recentSearchBox;
    private int catalogOffset,restoreLiveIndex=-1;
    /** 片单自动续页：正在加载下一页 / 已经到底了（避免反复空转） */
    private boolean catalogLoading,catalogDone;
    private String restoreGroup="";
    /** 局域网配置服务：只在源管理 / 订阅管理页面存在期间监听，离开即关闭 */
    private ConfigServer configServer;
    /** 访问口令：跨「关服务再开」保持不变，否则手机上已经打开的配置页会全部变成「页面已过期」 */
    private int configGeneration;
    private boolean foreground,configEnabled;
    /** 配置服务的访问地址 / 启动失败原因；null 表示正在启动 */
    private String configAddress,configProblem;
    private boolean configStarting;
    private long configStartAt;
    /**
     * 启动彻底失败后不再自动重试。
     *
     * 失败分支会重建页面，而重建又会调 ensureConfigServer：没有这道闸，
     * 「启动失败 → 重建 → 再启动」会一直循环，电视上表现为页面反复闪。
     * 交给用户点「重试」再放开。
     */
    private boolean configGaveUp;
    /**
     * 订阅同步、配置服务启动的专用线程。
     *
     * 不能用 workers：workers 里的任务都记在 tasks 上，每次 reset() 都会 cancel(true)。
     * 网页端点一次「立即更新」，紧接着 onChanged() 就重建页面，刚提交的同步任务
     * 立刻被中断；Android 在 socket 读上检查到中断会抛 InterruptedIOException("thread interrupted")，
     * 界面上显示成「失败：thread interrupted」。电视上点按钮不经过 onChanged，所以没有这个问题。
     * 这条线程上的任务只在页面销毁时优雅关闭（shutdown，不中断）。
     */
    private final ExecutorService syncTasks=Executors.newSingleThreadExecutor();
    private final Handler subscriptionTimer=new Handler(Looper.getMainLooper());
    private boolean autoSyncInProgress;
    private final Runnable subscriptionTick=new Runnable(){
        @Override public void run(){
            if(!foreground||isDestroyed())return;
            syncSubscriptions(false);
            subscriptionTimer.postDelayed(this,60L*1000);
        }
    };
    /**
     * 配置服务启动专用线程。
     *
     * 和 syncTasks 分开：订阅同步动辄等十几秒超时，若共用一条线程，
     * 进页面时「正在启动配置服务…」会一直排在那次同步后面，二维码迟迟不出来。
     */
    private final ExecutorService configTasks=Executors.newSingleThreadExecutor();
    /**
     * 片源列表的互斥锁。
     *
     * 官方清单同步、订阅同步、浏览器端改源三条路径都在做「读列表 → 合并 → 写回」，
     * 而且分别跑在不同线程上。不加锁时后写的会把前一次的结果整体覆盖掉 ——
     * 用户看到的现象是「我删掉的源又回来了」「刚加的订阅源少了几个」，
     * 看起来像崩溃，其实是被自己的另一次同步覆盖了。
     */
    private static final Object SOURCES_LOCK=Subscriptions.LOCK;

    // ---- 返回栈与位置保持 ----
    /**
     * 返回栈：只存一级页面（首页 / 点播 / 直播 / 我的）。
     * 二级页面（发现片单 / 收藏 / 观看记录 / 源管理）进入时压栈，
     * 返回时弹栈回到原来那一页，而不是一律回首页。
     */
    private final ArrayDeque<String> backStack=new ArrayDeque<>();
    /** 每个页面的视觉快照：滚动位置、搜索词、焦点落在哪张卡片上 */
    private final Map<String,Snapshot> snapshots=new HashMap<>();
    private final SourceFocusNavigator sourceFocus=new SourceFocusNavigator();
    private final Set<Integer> handledSourceDirections=new HashSet<>();
    /** 当前页的主滚动容器（首页 / 我的页） */
    private ScrollView mainScroll;
    /** section 标题与容器的关系（原来用 setTag 存的，和滚动快照的 tag 冲突） */
    private final Map<LinearLayout,TextView> sectionTitles=new IdentityHashMap<>();
    /** 从返回栈恢复页面时抑制再次压栈 */
    private boolean restoring;
    /** 初始焦点是否已经放到左侧导航（只做一次，避免从详情页返回时抢走恢复好的焦点） */
    private boolean focusInitialized,homeFocusSettled;
    /**
     * 快照里的焦点落在「还没画出来」的内容上时先记在这里。
     *
     * 首页的海报卡片要等片单请求回来才建，restoreSnapshot 那一刻根本找不到它 ——
     * 于是焦点留在搜索框上，用户切页回来就发现「又回到顶部的输入框了」。
     * 这里记下 key，等 posterRow() 把卡片画出来再对一次（见 applyPendingFocus）。
     */
    private String pendingFocus;
    private long pendingFocusAt;
    /** 列表的焦点位置同理：数据要多源回来才填满，等列表有了这么多项再落焦点 */
    private int pendingListFocus=-1;
    /** 首页推荐栏目管理弹框：增删改/调顺序后关掉旧的、按最新列表重开 */
    private Dialog categoryDialog;
    /** 「我的」页里「首页推荐栏目」那一行的副标题，改完栏目就地刷新文字 */
    private TextView categorySubtitle;

    private static final class Snapshot {
        int scrollY,listPosition,listTop;
        /** 列表里的焦点位置；-1 表示上次焦点不在列表上（列表项没有 contentDescription，只能靠位置记） */
        int listFocus=-1;
        String term,focusKey;
        final Map<String,Integer> hScroll=new HashMap<>();
    }

    @Override public void onCreate(Bundle b){
        super.onCreate(b);store=new Store(this);initSourceGraph();if(Ui.tv(this))setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE);
        boolean tv=Ui.tv(this),tablet=Ui.tablet(this),rail=tv||tablet;
        LinearLayout root=new LinearLayout(this);root.setOrientation(rail?LinearLayout.HORIZONTAL:LinearLayout.VERTICAL);Ui.inset(this,root);
        // 导航：电视 / 平板在左侧（电视 178dp 侧栏、平板 96dp 窄栏），手机在底部
        LinearLayout navWrap=rail?Ui.column(this):Ui.row(this);
        LinearLayout nav=rail?Ui.column(this):Ui.row(this);
        nav.setBackground(Ui.shape(Ui.SURFACE,Ui.LINE,20));Ui.padding(nav,tv?16:(tablet?8:4));
        if(!rail){navWrap.setBackground(Ui.shape(Ui.SURFACE,Ui.LINE,20));nav.setBackground(null);}
        if(tv){
            LinearLayout brand=Ui.row(this);
            TextView mark=Ui.label(this,"静",19,Ui.ON_ACCENT);mark.setGravity(Gravity.CENTER);mark.setBackground(Ui.circle(Ui.ACCENT));
            brand.addView(mark,new LinearLayout.LayoutParams(Ui.dp(this,38),Ui.dp(this,38)));
            TextView word=Ui.label(this,"静观 TV",17,Ui.TEXT);word.setTypeface(null,android.graphics.Typeface.BOLD);word.setPadding(Ui.dp(this,10),0,0,0);
            brand.addView(word);
            nav.addView(brand);nav.addView(Ui.gap(this,6));nav.addView(Ui.label(this,"发现你的下一部好片",11,Ui.MUTED));nav.addView(Ui.gap(this,22));
        }else if(tablet){
            LinearLayout brand=Ui.column(this);brand.setGravity(Gravity.CENTER_HORIZONTAL);brand.setPadding(0,Ui.dp(this,10),0,Ui.dp(this,14));
            TextView mark=Ui.label(this,"静",19,Ui.ON_ACCENT);mark.setGravity(Gravity.CENTER);mark.setBackground(Ui.circle(Ui.ACCENT));
            brand.addView(mark,new LinearLayout.LayoutParams(Ui.dp(this,36),Ui.dp(this,36)));
            TextView word=Ui.label(this,"静观 TV",13,Ui.TEXT);word.setTypeface(null,android.graphics.Typeface.BOLD);word.setGravity(Gravity.CENTER);
            brand.addView(word,new LinearLayout.LayoutParams(-1,-2));
            nav.addView(brand,new LinearLayout.LayoutParams(-1,-2));
        }
        String[] names={"首页","点播","直播","我的"};String[] keys={"home","vod","live","my"};Runnable[] actions={this::home,this::vod,this::live,this::mine};
        for(int n=0;n<names.length;n++){
            Button button=Ui.navigation(this,names[n],keys[n],actions[n]);navigation.put(keys[n],button);
            if(tv){LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(-1,Ui.dp(this,52));lp.setMargins(0,0,0,Ui.dp(this,10));nav.addView(button,lp);}
            else if(tablet){LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(-1,Ui.dp(this,68));lp.setMargins(0,0,0,Ui.dp(this,8));nav.addView(button,lp);}
            else nav.addView(button,new LinearLayout.LayoutParams(0,Ui.dp(this,62),1));
        }
        if(tv){nav.addView(new View(this),new LinearLayout.LayoutParams(1,0,1));nav.addView(Ui.label(this,"静观 TV · "+BuildConfig.VERSION_NAME,11,Ui.FAINT));}
        navWrap.addView(nav,new LinearLayout.LayoutParams(-1,-1));
        if(rail){
            LinearLayout.LayoutParams wrapLp;
            if(tv){wrapLp=new LinearLayout.LayoutParams(Ui.dp(this,178),-1);wrapLp.setMargins(Ui.dp(this,16),Ui.dp(this,16),0,Ui.dp(this,16));}
            else wrapLp=new LinearLayout.LayoutParams(Ui.dp(this,96),-1);
            root.addView(navWrap,wrapLp);
        }
        LinearLayout main=Ui.column(this);main.setPadding(Ui.dp(this,tv?28:(tablet?24:16)),Ui.dp(this,tv?16:(tablet?16:10)),Ui.dp(this,tv?28:(tablet?24:16)),0);LinearLayout header=Ui.row(this);
        headerView=header;
        // 二级页面在顶栏左侧给出返回入口：电视遥控器之外的路径也要能回上一级
        backButton=Ui.icon(this,"back","返回上一页",this::goBack);backButton.setVisibility(View.GONE);header.addView(backButton);
        pageTitle=Ui.heading(this,"");pageTitle.setGravity(Gravity.CENTER_VERTICAL);header.addView(pageTitle,new LinearLayout.LayoutParams(0,Ui.dp(this,52),1));main.addView(header);
        content=Ui.column(this);main.addView(content,new LinearLayout.LayoutParams(-1,0,1));status=Ui.label(this,"",12,Ui.MUTED);status.setMaxLines(2);status.setPadding(0,Ui.dp(this,6),0,Ui.dp(this,8));main.addView(status);
        root.addView(main,rail?new LinearLayout.LayoutParams(0,-1,1):new LinearLayout.LayoutParams(-1,0,1));
        // 搜索框上的手机输入二维码跟着焦点走：整棵树的焦点一变就重新判断一次。
        // 监听挂在 content 上（它整个进程只建这一份，reset() 只清子视图），不会重复注册。
        content.post(()->content.getViewTreeObserver().addOnGlobalFocusChangeListener((old,now)->syncSearchTip()));
        // 手机端导航在底部，电视 / 平板在左侧
        if(!rail)root.addView(navWrap,new LinearLayout.LayoutParams(-1,Ui.dp(this,72)));setContentView(root);channelHealth=store.object("channel-health");restorePage(b);
        if(!tv){root.setFocusableInTouchMode(true);root.requestFocus();}
        syncOfficialSources(false);
        // 在线订阅：用户自己填的 JSON 清单地址，按设定周期在前台拉取

        // 上一次启动异常退出的话，把崩溃现场摆出来：
        // 手机端往往连不上 adb，拿不到 logcat，用户光说「闪退了」没法定位，
        // 让他截图这一屏就够了。
        String crash=LibreTvApplication.pendingCrash(this);
        if(!crash.isEmpty())root.post(()->{
            try{
                LinearLayout box=Ui.column(this);
                box.addView(Ui.label(this,"上次启动时应用异常退出，以下是崩溃现场：",14,Ui.TEXT));
                box.addView(Ui.gap(this,10));
                box.addView(Ui.label(this,crash,11,Ui.MUTED));
                UiDialog.custom(this,"异常记录",box,null,null);
            }catch(Exception ignored){}
        });
    }
    private boolean current(int token){return generation==token&&!isFinishing()&&!isDestroyed();}

    // ================= 页面栈与快照 =================

    /** 记录当前页面的视觉状态：滚动位置、搜索词、焦点位置 */
    private void saveSnapshot(){
        if(page==null||page.isEmpty())return;
        Snapshot s=snapshots.get(page);if(s==null){s=new Snapshot();snapshots.put(page,s);}
        s.scrollY=mainScroll==null?0:mainScroll.getScrollY();
        s.listPosition=list==null?-1:list.getFirstVisiblePosition();
        s.listTop=list==null?0:list.getTop();
        s.term=query==null?"":query.getText().toString();
        s.focusKey=focusedKey();
        if(page.equals("sources")&&SourceFocusNavigator.keyOf(getCurrentFocus())==null&&sourceFocus.lastKey()!=null)
            s.focusKey=sourceFocus.lastKey();
        s.listFocus=list!=null&&list.hasFocus()?list.getSelectedItemPosition():-1;
        s.hScroll.clear();
        collectScroll(content,s.hScroll);
    }
    /** 重建页面后把视觉状态还原回去 —— 用户返回时看到的还是刚才那一屏 */
    private void restoreSnapshot(){
        final int snapshotGeneration=generation;
        Snapshot s=snapshots.get(page);
        // 没有快照也要往下走：最后那段「把焦点放回内容区」的兜底正是给首次进入的页面准备的。
        // 以前这里 s==null 直接 return，焦点就交给系统按几何位置自己挑，
        // 而它的遍历顺序永远先碰到侧栏 —— 于是不管当前在哪一页，焦点框都跳到「首页」。
        final String term=s==null?null:s.term;
        final int scrollY=s==null?0:s.scrollY,listPosition=s==null?-1:s.listPosition,listTop=s==null?0:s.listTop;
        final Map<String,Integer> scrolls=s==null?new HashMap<String,Integer>():new HashMap<>(s.hScroll);
        final String focusKey=s==null?null:s.focusKey;
        final int listFocus=s==null?-1:s.listFocus;
        final View root=content;
        if(query!=null&&term!=null&&!term.isEmpty()&&query.getText().length()==0)query.setText(term);
        if(mainScroll!=null&&scrollY>0){
            final ScrollView scroll=mainScroll;
            scroll.post(()->{if(current(snapshotGeneration))scroll.scrollTo(0,scrollY);});
        }
        if(list!=null&&listPosition>=0)list.post(()->{if(current(snapshotGeneration)&&list!=null)list.setSelectionFromTop(listPosition,listTop);});
        // 列表里的焦点单独还原：列表项是运行时生成的、没有 contentDescription，
        // 只认得出「第几项」。setSelection 会顺手把该项顶到第一行，
        // 所以紧接着再把滚动位置压回去，最后才 requestFocus。
        if(list!=null&&listFocus>=0){
            pendingListFocus=listFocus;
            list.post(()->{
                if(!current(snapshotGeneration)||list==null||list.getCount()<=listFocus)return;   // 还没数据：等 refresh() 里再落
                pendingListFocus=-1;
                list.setSelection(listFocus);
                if(listPosition>=0)list.setSelectionFromTop(listPosition,listTop);
                list.requestFocus();
            });
        }
        for(Map.Entry<String,Integer> e:scrolls.entrySet()){
            int x=e.getValue();if(x<=0)continue;
            View target=findByTag(root,e.getKey());
            if(target instanceof HorizontalScrollView)((HorizontalScrollView)target).post(()->((HorizontalScrollView)target).scrollTo(x,0));
        }
        if(root==null)return;
        root.post(()->{
            if(!current(snapshotGeneration))return;
            View v=focusKey==null?null:findByDesc(root,focusKey);
            if(v!=null){v.requestFocus();pendingFocus=null;return;}
            // 记在异步内容上（首页海报要等片单回来才建）：先挂着，画出来再对一次
            rememberPendingFocus(focusKey);
            // 记不到、也找不到原来的焦点：只在内容区完全没有焦点时才兜底，
            // 用户已经自己走进内容区的话不要再抢。
            if(root.hasFocus())return;
            focusContentOrNav();
        });
    }
    /**
     * 焦点兜底：先给内容区第一个可聚焦控件，内容区实在没有可聚焦的东西就停在当前页对应的导航项上。
     *
     * 目的只有一个 —— 顶掉系统的默认焦点选择。让系统自己挑，它按「从根节点往下遍历」的顺序，
     * 第一个可聚焦的往往是侧栏最上面的「首页」，用户明明站在「源管理」或「订阅」里，
     * 焦点框却落到「首页」上，按 OK 还会直接跳回首页，这就是「动不动就跳首页」的由来。
     */
    private void focusContentOrNav(){
        View first=firstFocusable(content);
        if(first!=null){first.requestFocus();return;}
        Button nav=navigation.get(navKey());
        if(nav!=null&&nav.isShown())nav.requestFocus();
    }
    /** 当前页面挂在哪个一级导航下：二级页面（源管理、订阅、收藏、记录）都算「我的」 */
    private String navKey(){
        if(page==null||page.isEmpty())return "home";
        if(page.startsWith("catalog"))return "vod";
        if(page.equals("home")||page.equals("vod")||page.equals("live")||page.equals("my"))return page;
        return "my";
    }
    /** 内容区里第一个「能用遥控器选中」的控件；列表整体算一个，不再往 item 里钻 */
    private View firstFocusable(View v){
        if(v==null||v.getVisibility()!=View.VISIBLE)return null;
        if(v instanceof AbsListView)return v.isFocusable()?v:null;
        if(v instanceof ViewGroup){
            ViewGroup g=(ViewGroup)v;
            for(int n=0;n<g.getChildCount();n++){View found=firstFocusable(g.getChildAt(n));if(found!=null)return found;}
            return null;
        }
        return v.isFocusable()?v:null;
    }
    /** 整窗都没有焦点时（从播放器、系统弹窗回来常见）就近恢复，别让它跳到「首页」 */
    private void restoreFocusAfterFocusLoss(){
        if(getWindow().getDecorView().findFocus()!=null)return;
        Snapshot s=snapshots.get(page);
        String key=s==null?null:s.focusKey;
        View target=key==null?null:findByDesc(content,key);
        if(target!=null){target.requestFocus();return;}
        focusContentOrNav();
    }
    private void rememberPendingFocus(String key){
        if(key==null||key.isEmpty()){pendingFocus=null;return;}
        pendingFocus=key;
        pendingFocusAt=System.currentTimeMillis();
    }
    /**
     * 异步内容画出来了：如果快照里的焦点正是它，补一次 requestFocus。
     *
     * 只接管「焦点还停在搜索框」这一种情况 —— 用户已经自己按方向键走开了，
     * 这时候再把焦点抢回来才是打扰。另外给 8 秒窗口，太久了同样视为用户已接管。
     */
    private void applyPendingFocus(){
        String key=pendingFocus;
        if(key==null)return;
        if(System.currentTimeMillis()-pendingFocusAt>8000){pendingFocus=null;return;}
        View target=findByDesc(content,key);
        if(target==null)return;
        View now=getWindow().getDecorView().findFocus();
        if(now!=null&&now!=query)return;   // 用户已经自己挪过焦点
        pendingFocus=null;
        target.requestFocus();
    }
    /**
     * 菜单键：把当前页拉回顶部。
     *
     * 长页面（首页、源管理、订阅）滚在 mainScroll 上，点播 / 直播是整块滚在列表里，
     * 两条路都走。焦点如果还停在下方，按一下方向键系统又会把它拽回来，
     * 所以顺手把焦点交给滚动容器里的第一个控件。
     */
    private boolean returnToTop(){
        int slop=Ui.dp(this,4);
        if(mainScroll!=null&&mainScroll.getScrollY()>slop){
            mainScroll.smoothScrollTo(0,0);
            if(mainScroll.hasFocus()){
                View first=firstFocusable(mainScroll);
                if(first!=null&&first!=mainScroll)first.requestFocus();
            }
            return true;
        }
        if(list!=null&&list.getFirstVisiblePosition()>0){
            list.setSelectionFromTop(0,0);
            return true;
        }
        return false;
    }
    private String focusedKey(){
        return focusIdentity(getWindow().getDecorView().findFocus());
    }
    private static String focusIdentity(View view){
        String key=SourceFocusNavigator.keyOf(view);
        if(key!=null)return key;
        if(view==null||view.getContentDescription()==null)return null;
        String description=view.getContentDescription().toString();
        return description.isEmpty()?null:description;
    }
    private void collectScroll(View v,Map<String,Integer> out){
        if(v instanceof HorizontalScrollView&&v.getTag() instanceof String){Object t=v.getTag();out.put((String)t,((HorizontalScrollView)v).getScrollX());}
        if(v instanceof ViewGroup){ViewGroup g=(ViewGroup)v;for(int n=0;n<g.getChildCount();n++)collectScroll(g.getChildAt(n),out);}
    }
    private View findByTag(View v,String tag){
        if(tag.equals(v.getTag()))return v;
        if(v instanceof ViewGroup){ViewGroup g=(ViewGroup)v;for(int n=0;n<g.getChildCount();n++){View r=findByTag(g.getChildAt(n),tag);if(r!=null)return r;}}
        return null;
    }
    private View findByDesc(View v,String desc){
        if(v==null||desc==null)return null;   // 防御：desc 为空时别再往下走，否则 desc.equals(...) 直接 NPE
        String own=focusIdentity(v);
        if(desc.equals(own)&&v.isFocusable())return v;
        if(v instanceof ViewGroup){ViewGroup g=(ViewGroup)v;for(int n=0;n<g.getChildCount();n++){View r=findByDesc(g.getChildAt(n),desc);if(r!=null)return r;}}
        return null;
    }
    /** 二级页面才压栈：一级页面之间切换是平移，不是「进入下一层」 */
    private void pushBack(){if(restoring)return;if(page==null||page.isEmpty())return;if(!isPrimary(page))return;backStack.push(page);}
    private static boolean isPrimary(String key){return key.equals("home")||key.equals("vod")||key.equals("live")||key.equals("my");}
    /** 按栈回到指定页面 */
    private void goTo(String key){
        restoring=true;
        try{
            if(key.equals("home"))home();else if(key.equals("vod"))vod();else if(key.equals("live"))live();else if(key.equals("my"))mine();
            else if(key.startsWith("catalog:")){String rest=key.substring(8);int cut=rest.indexOf(':');String type=cut<0?rest:rest.substring(0,cut);String tag=cut<0?"热门":rest.substring(cut+1);browse(type,tag);}
            else if(key.equals("favorites"))saved("favorites");else if(key.equals("history"))saved("history");else if(key.equals("sources"))sources();else if(key.equals("subs"))subscriptions();
        }finally{restoring=false;}
    }
    /** 顶栏返回按钮：先按栈回上一级，栈空才回首页 */
    private void goBack(){
        if(!backStack.isEmpty()){String target=backStack.pop();goTo(target);return;}
        if(!page.equals("home")){goTo("home");return;}
    }

    // ================= 页面 =================

    /**
     * 「今日精选」卡的底色：常态白卡，聚焦时整卡换成青绿实心（配白字）。
     * 手机只点按钮，卡片本身不可聚焦。
     */
    private static android.graphics.drawable.Drawable heroState(){
        android.graphics.drawable.StateListDrawable s=new android.graphics.drawable.StateListDrawable();
        s.addState(new int[]{android.R.attr.state_focused},Ui.shape(Ui.ACCENT,0,18));
        s.addState(new int[]{},Ui.shape(Ui.SURFACE,Ui.LINE,18));
        return s;
    }
    /** 评分/年份/类型拼成一行元信息（空项自动跳过） */
    private static String metaLine(Catalog.Item item){
        StringBuilder out=new StringBuilder();
        if(!item.rating.isEmpty())out.append(item.rating).append("分");
        if(!item.year.isEmpty()){if(out.length()>0)out.append(" · ");out.append(item.year);}
        if(!item.category.isEmpty()){if(out.length()>0)out.append(" · ");out.append(item.category);}
        return out.toString();
    }
    /** 毫秒进度转成「12:34 / 1:02:03」 */
    private static String clock(long ms){
        long total=Math.max(0,ms/1000),h=total/3600,m=(total%3600)/60,s=total%60;
        return h>0?String.format(Locale.ROOT,"%d:%02d:%02d",h,m,s):String.format(Locale.ROOT,"%02d:%02d",m,s);
    }
    /** 手机首页顶栏：品牌标 + 可点击搜索条（点击进入点播页并聚焦输入框） */
    private View homeTopBar(){
        LinearLayout row=Ui.row(this);row.setPadding(Ui.dp(this,2),Ui.dp(this,2),Ui.dp(this,2),Ui.dp(this,2));
        TextView mark=Ui.label(this,"静",15,Ui.ON_ACCENT);mark.setGravity(Gravity.CENTER);mark.setBackground(Ui.circle(Ui.ACCENT));
        row.addView(mark,new LinearLayout.LayoutParams(Ui.dp(this,30),Ui.dp(this,30)));
        TextView word=Ui.label(this,"静观 TV",18,Ui.TEXT);word.setTypeface(null,android.graphics.Typeface.BOLD);word.setPadding(Ui.dp(this,8),0,0,0);row.addView(word);
        LinearLayout bar=Ui.row(this);bar.setBackground(Ui.shape(Ui.SURFACE,0));bar.setPadding(Ui.dp(this,12),0,Ui.dp(this,12),0);bar.setClickable(true);
        NavIcon glass=new NavIcon("search",Ui.dp(this,18),Ui.MUTED);glass.setBounds(0,0,Ui.dp(this,18),Ui.dp(this,18));
        ImageView icon=new ImageView(this);icon.setImageDrawable(glass);bar.addView(icon,new LinearLayout.LayoutParams(Ui.dp(this,18),Ui.dp(this,18)));
        TextView hint=Ui.label(this,"搜索电影、剧集",13,Ui.MUTED);hint.setPadding(Ui.dp(this,8),0,0,0);bar.addView(hint);
        bar.setContentDescription("搜索电影、剧集");
        bar.setOnClickListener(v->openSearch());
        LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(0,Ui.dp(this,40),1);lp.setMargins(Ui.dp(this,12),0,0,0);row.addView(bar,lp);
        return row;
    }
    private void openSearch(){
        if(!"vod".equals(page)){Snapshot s=snapshots.get("vod");if(s!=null)s.term="";vod();}
        if(query!=null)query.post(()->{if(!isFinishing()&&!isDestroyed()&&query!=null)query.requestFocus();});
    }
    private void home(){
        reset("home");
        boolean tv=Ui.tv(this),tablet=Ui.tablet(this);
        if(tv||tablet){searchBox("搜索电影、剧集",()->{String term=query.getText().toString().trim();if(!term.isEmpty())namedSearch(term);});}
        else {content.addView(homeTopBar());content.addView(Ui.gap(this,4));}
        LinearLayout body=Ui.column(this);mainScroll=Ui.scroll(this,body);content.addView(mainScroll,new LinearLayout.LayoutParams(-1,0,1));
        // 今日精选：白卡，左文右图。数据里只有 2:3 竖版海报，右侧用竖版海报（不做 16:9 裁切背景）
        FrameLayout hero=new FrameLayout(this);hero.setBackground(Ui.shape(Ui.SURFACE,Ui.LINE,18));
        LinearLayout words=Ui.row(this);Ui.padding(words,tablet?16:14);
        LinearLayout copy=Ui.column(this);
        TextView kicker=Ui.label(this,"今日精选",tv?13:12,Ui.ACCENT);kicker.setTypeface(null,android.graphics.Typeface.BOLD);copy.addView(kicker);copy.addView(Ui.gap(this,6));
        TextView featured=Ui.label(this,"发现下一部好故事",tv?30:(tablet?25:21),Ui.TEXT);featured.setTypeface(null,android.graphics.Typeface.BOLD);featured.setMaxLines(1);featured.setEllipsize(android.text.TextUtils.TruncateAt.END);copy.addView(featured);
        TextView heroMeta=Ui.label(this,"从你的片源里挑一部今晚的",tv?15:13,Ui.MUTED);copy.addView(Ui.gap(this,6));copy.addView(heroMeta);
        copy.addView(Ui.gap(this,tv?16:12));
        Button action=Ui.primary(this,"电影片单",()->browse("movie","热门"));copy.addView(action);
        words.addView(copy,new LinearLayout.LayoutParams(0,-2,1));
        // 电视端整张「今日精选」卡是一个焦点体：聚焦时整片换青绿实心底，按确认沿用按钮动作
        action.setFocusable(false);action.setFocusableInTouchMode(false);
        Ui.focusable(hero,this);hero.setContentDescription("今日精选");
        hero.setBackground(heroState());
        if(tv){
            hero.setClickable(true);
            hero.setOnClickListener(v->action.performClick());
        }
        hero.setOnFocusChangeListener((v,focused)->{
            kicker.setTextColor(focused?0xE8FFFFFF:Ui.ACCENT);
            featured.setTextColor(focused?Ui.ON_ACCENT:Ui.TEXT);
            heroMeta.setTextColor(focused?0xD8FFFFFF:Ui.MUTED);
        });
        hero.addView(words,new FrameLayout.LayoutParams(-1,-1));
        int coverW=tv?128:(tablet?112:100);
        ImageView cover=new ImageView(this);cover.setScaleType(ImageView.ScaleType.CENTER_CROP);Ui.clipRound(cover,0);
        FrameLayout.LayoutParams coverLp=new FrameLayout.LayoutParams(Ui.dp(this,coverW),-1,Gravity.END|Gravity.CENTER_VERTICAL);
        int coverMargin=tv?12:10;coverLp.setMargins(0,Ui.dp(this,coverMargin),Ui.dp(this,coverMargin),Ui.dp(this,coverMargin));hero.addView(cover,coverLp);
        body.addView(hero,new LinearLayout.LayoutParams(-1,Ui.dp(this,tv?200:(tablet?184:176))));body.addView(Ui.gap(this,14));
        List<Catalog.Item> history=store.items("history");
        if(!history.isEmpty()){LinearLayout recent=section(body,"最近观看",()->saved("history"));posterRow(recent,"recent",history.subList(0,Math.min(8,history.size())),true);}
        int token=generation;
        // 首页栏目来自 DoubanCategories：默认两栏「热门电影 / 热播剧集」，可在「我的 → 首页推荐栏目」增删改。
        // 「今日精选」大卡挂在第一个电影栏目上；没有电影栏目时保持默认文案与「电影片单」入口。
        List<DoubanCategories.Cat> cats=DoubanCategories.list(store);
        DoubanCategories.Cat heroCat=null;
        for(DoubanCategories.Cat cat:cats)if("movie".equals(cat.type)){heroCat=cat;break;}
        if(heroCat!=null&&!heroCat.tag.equals("热门")){final String heroTag=heroCat.tag;action.setOnClickListener(v->browse("movie",heroTag));}
        for(DoubanCategories.Cat cat:cats)homeSection(body,cat,token,cat==heroCat?cover:null,cat==heroCat?featured:null,cat==heroCat?action:null,cat==heroCat?heroMeta:null);
        body.addView(Ui.gap(this,20));status.setText("热门推荐 · 点击海报查找片源");
    }
    private LinearLayout section(LinearLayout parent,String name,Runnable more){parent.addView(Ui.gap(this,14));LinearLayout head=Ui.row(this);head.addView(Ui.sectionTitle(this,name),new LinearLayout.LayoutParams(0,-2,1));Button link=Ui.moreLink(this,"更多",more);link.setContentDescription(name+" 更多");head.addView(link);parent.addView(head);LinearLayout box=Ui.column(this);sectionTitles.put(box,(TextView)head.getChildAt(0));parent.addView(box);return box;}
    private void posterRow(LinearLayout box,String key,List<Catalog.Item> cards){posterRow(box,key,cards,false);}
    private void posterRow(LinearLayout box,String key,List<Catalog.Item> cards,boolean recent){box.removeAllViews();HorizontalScrollView scroll=new HorizontalScrollView(this);scroll.setHorizontalScrollBarEnabled(false);scroll.setClipToPadding(false);scroll.setTag("h:"+key);LinearLayout row=Ui.row(this);row.setPadding(Ui.dp(this,3),Ui.dp(this,6),Ui.dp(this,3),Ui.dp(this,6));int width=Ui.tv(this)?128:(Ui.tablet(this)?124:104);for(Catalog.Item item:cards){String sub=null;if(recent){long position=store.position(item.url);if(position>0)sub="看到 "+clock(position);}View card=Ui.poster(this,item,width,sub,()->open(item));LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(Ui.dp(this,width),-2);lp.setMargins(0,0,Ui.dp(this,10),0);row.addView(card,lp);}scroll.addView(row);box.addView(scroll);
        // 卡片刚画出来：如果上次离开这页时焦点就在某一张上，这时候才能把它找回来
        applyPendingFocus();}
    private void homeSection(LinearLayout body,DoubanCategories.Cat cat,int token,ImageView hero,TextView title,Button action,TextView meta){final String name=cat.name,type=cat.type,tag=cat.tag,key="cat:"+cat.id;LinearLayout box=section(body,name,()->browse(type,tag));List<Catalog.Item> cached=Discover.cached(store,type,tag);if(!cached.isEmpty()){posterRow(box,key,cached.subList(0,Math.min(12,cached.size())));if(hero!=null){Catalog.Item first=cached.get(0);Images.load(this,first.poster,hero);title.setText(first.title);if(meta!=null)meta.setText(metaLine(first));action.setText("找片源");action.setOnClickListener(v->open(first));}}else{LinearLayout skeleton=Ui.row(this);for(int n=0;n<3;n++){View placeholder=new View(this);placeholder.setBackground(Ui.shape(Ui.CHIP,0));LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(0,Ui.dp(this,160),1);lp.setMargins(Ui.dp(this,3),Ui.dp(this,8),Ui.dp(this,3),0);skeleton.addView(placeholder,lp);}box.addView(skeleton);}
        tasks.add(workers.submit(()->{try{List<Catalog.Item> loaded=Discover.load(store,type,tag,0);runOnUiThread(()->{if(!current(token))return;List<Catalog.Item> cards=Discover.eligible(store,loaded);posterRow(box,key,cards.subList(0,Math.min(12,cards.size())));TextView titleView=sectionTitles.get(box);if(titleView!=null)titleView.setText(!cards.isEmpty()&&!cards.get(0).source.isEmpty()?(type.equals("tv")?"剧集 · 最近更新":"电影 · 最近更新"):name);if(hero!=null&&!cards.isEmpty()){Catalog.Item first=cards.get(0);Images.load(this,first.poster,hero);title.setText(first.title);if(meta!=null)meta.setText(metaLine(first));action.setText("找片源");action.setOnClickListener(v->open(first));}});}catch(Exception e){runOnUiThread(()->{if(!current(token))return;List<Catalog.Item> usable=Discover.eligible(store,cached);if(!usable.isEmpty()){posterRow(box,key,usable.subList(0,Math.min(12,usable.size())));return;}box.removeAllViews();box.addView(Ui.label(this,"片单暂未加载成功，仍可直接搜索影片",14,Ui.MUTED));box.addView(Ui.soft(this,"重新加载",this::home));});}}));
    }
    /** 进入「点播」页并切到指定类型/标签（首页「更多」、精选卡、旧 catalog 路由都走这里） */
    private void browse(String type,String tag){
        catalogType=type;catalogTag=tag;
        Snapshot s=snapshots.get("vod");if(s!=null)s.term="";
        if("vod".equals(page)){restartDiscovery();return;}
        vodSearchMode=false;vod();
    }
    private boolean isCatalogPage(){return "vod".equals(page)&&!vodSearchMode;}
    private List<String> tagsFor(String type){
        List<String> tags=new ArrayList<>(Arrays.asList(type.equals("movie")?new String[]{"热门","最新","经典","豆瓣高分","华语","欧美","动画"}:new String[]{"热门","国产剧","美剧","韩剧","日剧","综艺","纪录片"}));
        if(catalogTag!=null&&!catalogTag.isEmpty()&&!tags.contains(catalogTag))tags.add(catalogTag);
        return tags;
    }
    private void switchCatalogType(String type){
        if(type.equals(catalogType)&&!vodSearchMode)return;
        catalogType=type;if(!tagsFor(type).contains(catalogTag))catalogTag="热门";
        restartDiscovery();
    }
    private void switchCatalogTag(String tag){if(tag.equals(catalogTag)&&!vodSearchMode)return;catalogTag=tag;restartDiscovery();}
    /** 切回发现模式（清空搜索词与结果，按当前类型/标签重新拉片单） */
    private void restartDiscovery(){
        vodSearchMode=false;
        if(query!=null)query.setText("");
        items.clear();shown.clear();grouped.clear();
        catalogOffset=0;catalogDone=false;catalogLoading=false;
        renderVodHeader();updateVodEmpty();
        if(list!=null)refresh();
        loadCatalog(false);resetVodStatus();
    }
    private void exitSearch(){restartDiscovery();}
    private void resetVodStatus(){
        if("vod".equals(page)&&!vodSearchMode)status.setText("输入片名后点击搜索 · 已配置 "+sourcesOf("vod").size()+" 个点播源");
    }
    private void updateVodEmpty(){
        if(emptyTitle==null)return;
        if(vodSearchMode){emptyTitle.setText(items.isEmpty()&&shown.isEmpty()?"想看什么，搜一下":"正在全源搜索…");emptyHint.setText("输入片名，查找所有已启用的片源");}
        else {emptyTitle.setText(catalogLoading?"正在加载片单…":"正在准备片单");emptyHint.setText("输入片名后点击搜索，或从片单中挑选");}
    }
    private void loadCatalog(boolean more){
        // 自动续页：同一时间只跑一个请求；已经到底或正在搜索就不再空转
        if(more&&(catalogLoading||catalogDone||vodSearchMode))return;
        if(more)catalogLoading=true;
        final int token=generation;final int offset=more?catalogOffset+24:0;status.setText(more?"正在加载更多…":"正在加载"+catalogTag+"片单…");
        tasks.add(workers.submit(()->{try{List<Catalog.Item> cards=Discover.load(store,catalogType,catalogTag,offset);runOnUiThread(()->{if(!current(token))return;if(!more)shown.clear();else{List<Catalog.Item> usable=Discover.eligible(store,shown);shown.clear();shown.addAll(usable);}Set<String> known=new HashSet<>();for(Catalog.Item i:shown)known.add(Catalog.titleKey(i.title));int added=0;for(Catalog.Item i:Discover.eligible(store,cards))if(known.add(Catalog.titleKey(i.title))){shown.add(i);added++;}catalogOffset=offset;catalogLoading=false;if(added==0)catalogDone=true;refresh();focusGrid();
            if(shown.isEmpty()&&emptyTitle!=null){emptyTitle.setText("暂无片单内容");emptyHint.setText("可在「我的 → 首页片单来源」切换，或直接点击搜索");}
            status.setText(!more&&shown.isEmpty()?"没有找到片单内容":(added==0?"已经到底了":"共 "+shown.size()+" 部 · 点击海报查找片源 · 到底自动加载"));});}catch(Exception e){runOnUiThread(()->{if(current(token)){catalogLoading=false;status.setText("片单暂不可用，可重试或直接搜索影片");if(emptyTitle!=null&&shown.isEmpty()){emptyTitle.setText("片单暂不可用");emptyHint.setText("点「重新加载」再试，或输入片名搜索");}}});}}));
    }
    private void mine(){
        reset("my");
        boolean tv=Ui.tv(this);
        LinearLayout body=Ui.column(this);mainScroll=Ui.scroll(this,body);content.addView(mainScroll,new LinearLayout.LayoutParams(-1,0,1));
        LinearLayout left=Ui.column(this);
        // 顶部：品牌标 + 标题 + 副标题
        LinearLayout header=Ui.row(this);header.setGravity(Gravity.CENTER_VERTICAL);
        TextView mark=Ui.label(this,"静",18,Ui.ON_ACCENT);mark.setGravity(Gravity.CENTER);mark.setBackground(Ui.circle(Ui.ACCENT));
        int markSize=Ui.dp(this,tv?48:44);header.addView(mark,new LinearLayout.LayoutParams(markSize,markSize));
        LinearLayout names=Ui.column(this);LinearLayout.LayoutParams namesLp=new LinearLayout.LayoutParams(0,-2,1);namesLp.setMargins(Ui.dp(this,12),0,0,0);header.addView(names,namesLp);
        names.addView(Ui.heading(this,"我的放映厅"));names.addView(Ui.gap(this,4));
        names.addView(Ui.label(this,"收藏喜欢的内容，接着上次的进度看",tv?14:13,Ui.MUTED));
        left.addView(header);
        left.addView(Ui.gap(this,tv?16:14));
        // 三格统计：收藏 / 记录 / 片源
        LinearLayout stats=Ui.row(this);
        String[] counts={String.valueOf(store.array("favorites").length()),String.valueOf(store.array("history").length()),String.valueOf(store.array("sources").length())};
        String[] labels={"收藏","记录","片源"};
        for(int n=0;n<3;n++){
            LinearLayout cell=Ui.column(this);cell.setGravity(Gravity.CENTER);cell.setBackground(Ui.shape(Ui.SURFACE,0));
            TextView num=Ui.label(this,counts[n],tv?21:20,Ui.TEXT);num.setTypeface(null,android.graphics.Typeface.BOLD);num.setGravity(Gravity.CENTER);cell.addView(num);
            cell.addView(Ui.gap(this,2));
            TextView lab=Ui.label(this,labels[n],12,Ui.MUTED);lab.setGravity(Gravity.CENTER);cell.addView(lab);
            LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(0,Ui.dp(this,tv?88:68),1);lp.setMargins(Ui.dp(this,4),0,Ui.dp(this,4),0);stats.addView(cell,lp);
        }
        left.addView(stats);
        if(tv){
            // 电视端：右侧常驻配置二维码（手机扫一下就能改栏目/源），高度与左列对齐
            LinearLayout top=Ui.row(this);top.setGravity(Gravity.TOP);
            top.addView(left,new LinearLayout.LayoutParams(0,-2,1));
            LinearLayout qr=Ui.column(this);qr.setGravity(Gravity.TOP|Gravity.CENTER_HORIZONTAL);
            LinearLayout.LayoutParams qlp=new LinearLayout.LayoutParams(Ui.dp(this,150),-2);qlp.setMargins(Ui.dp(this,16),0,Ui.dp(this,4),0);
            top.addView(qr,qlp);body.addView(top);
            mineTopLeft=left;mineQrBox=qr;mineQrFitPass=0;renderMineQr();
        }else body.addView(left);
        body.addView(Ui.gap(this,14));
        // 快捷砖：我的收藏 / 观看记录
        LinearLayout tiles=Ui.row(this);
        LinearLayout.LayoutParams t1=new LinearLayout.LayoutParams(0,Ui.dp(this,tv?106:102),1);t1.setMargins(0,0,Ui.dp(this,5),0);
        tiles.addView(mineTile("star","我的收藏",counts[0]+" 部影片与频道",true,()->saved("favorites")),t1);
        LinearLayout.LayoutParams t2=new LinearLayout.LayoutParams(0,Ui.dp(this,tv?106:102),1);t2.setMargins(Ui.dp(this,5),0,0,0);
        tiles.addView(mineTile("list","观看记录","继续上次的进度",false,()->saved("history")),t2);
        body.addView(tiles);
        body.addView(Ui.gap(this,18));
        // 设置与服务：分组白底列表（每行可聚焦，整行换淡青底）
        body.addView(Ui.label(this,"设置与服务",12,Ui.MUTED));body.addView(Ui.gap(this,6));
        LinearLayout list=Ui.column(this);list.setBackground(Ui.shape(Ui.SURFACE,0));
        settingsRow(list,"源管理","添加片源、启用开关、查看健康状态",this::sources);
        settingsDivider(list);
        settingsRow(list,"批量测活",null,()->UiDialog.list(this,"批量测活",new String[]{"所有源地址","所有直播频道"},-1,n->ProbeActivity.launch(this,n==0?"sources":"allChannels")));
        settingsDivider(list);
        settingsRow(list,"首页片单来源","豆瓣热门或已启用片源的最近更新",this::recommendSettings);
        settingsDivider(list);
        categorySubtitle=settingsRow(list,"首页推荐栏目",categorySummary(),this::categorySettings);
        settingsDivider(list);
        settingsRow(list,"配置导入 / 导出","备份源、收藏与观看记录",this::transfer);
        if(!tv){settingsDivider(list);settingsRow(list,"扫码改配置","用电脑或手机浏览器修改源与栏目",this::openConfigQr);}
        settingsDivider(list);
        settingsRow(list,"隐私与许可","本地数据与开源信息",this::privacy);
        settingsDivider(list);
        settingsRow(list,"关于 静观 TV",BuildConfig.VERSION_NAME,this::about);
        body.addView(list);
        body.addView(Ui.gap(this,20));
        status.setText("数据保存在本机 · 无需账号");
    }
    /** 快捷砖：图标 + 标题 + 说明；收藏砖淡青底、记录砖白底，聚焦统一换淡青实心底 */
    private View mineTile(String icon,String title,String subtitle,boolean accent,final Runnable action){
        LinearLayout tile=Ui.column(this);tile.setGravity(Gravity.CENTER);tile.setPadding(Ui.dp(this,10),Ui.dp(this,9),Ui.dp(this,10),Ui.dp(this,9));
        android.graphics.drawable.StateListDrawable bg=new android.graphics.drawable.StateListDrawable();
        bg.addState(new int[]{android.R.attr.state_focused},Ui.shape(Ui.ACCENT_LIGHT,0));
        bg.addState(new int[]{},Ui.shape(accent?Ui.ACCENT_SOFT:Ui.CARD,0));
        tile.setBackground(bg);
        ImageView iconView=new ImageView(this);NavIcon draw=new NavIcon(icon,Ui.dp(this,26),Ui.ACCENT_DEEP);draw.setBounds(0,0,Ui.dp(this,26),Ui.dp(this,26));iconView.setImageDrawable(draw);
        tile.addView(iconView,new LinearLayout.LayoutParams(Ui.dp(this,26),Ui.dp(this,26)));
        tile.addView(Ui.gap(this,6));
        TextView head=Ui.label(this,title,17,accent?Ui.ACCENT_DEEP:Ui.TEXT);head.setTypeface(null,android.graphics.Typeface.BOLD);head.setGravity(Gravity.CENTER);tile.addView(head);
        tile.addView(Ui.gap(this,3));
        TextView sub=Ui.label(this,subtitle,12,Ui.MUTED);sub.setSingleLine(true);sub.setEllipsize(android.text.TextUtils.TruncateAt.END);sub.setGravity(Gravity.CENTER);tile.addView(sub);
        Ui.focusable(tile,this);tile.setClickable(true);tile.setContentDescription(title);
        tile.setOnClickListener(v->action.run());
        tile.setOnFocusChangeListener((v,focused)->{head.setTextColor(focused?Ui.TEXT:(accent?Ui.ACCENT_DEEP:Ui.TEXT));sub.setTextColor(focused?Ui.TEXT:Ui.MUTED);});
        return tile;
    }
    private TextView settingsRow(LinearLayout list,String title,String subtitle,Runnable action){
        LinearLayout row=Ui.menuRow(this,title,subtitle,action);
        list.addView(row,new LinearLayout.LayoutParams(-1,-2));
        return (TextView)row.getTag();
    }
    private void settingsDivider(LinearLayout list){
        View line=new View(this);line.setBackgroundColor(Ui.CHIP);list.addView(line,new LinearLayout.LayoutParams(-1,1));
    }
    /** 手机 / 平板：按需启动配置服务并弹出二维码（电视端走「我的」页右上角常驻码） */
    private void openConfigQr(){
        configEnabled=true;configGaveUp=false;configProblem=null;
        ensureConfigServer();waitConfigQr(0);
    }
    private void waitConfigQr(int attempt){
        if(!foreground||!page.equals("my")||isFinishing()||isDestroyed())return;
        if(configProblem!=null){Ui.message(this,configProblem);return;}
        if(configAddress!=null){showQrDialog(configAddress);return;}
        if(attempt>=30){Ui.message(this,"配置服务启动超时，请重试");return;}
        content.postDelayed(()->waitConfigQr(attempt+1),300);
    }
    /**
     * 画「我的」页右上角那张二维码。
     *
     * 服务还没绑好端口时先放一行占位，不阻塞整页；绑成功后 ensureConfigServer 会回来重画。
     * 二维码本身不可聚焦（遥控器不该停在它上面），但可以点开放大 —— 电视挂墙上时人站得远。
     */
    private void renderMineQr(){
        LinearLayout box=mineQrBox;
        if(box==null||isFinishing()||isDestroyed())return;
        box.removeAllViews();
        if(!configEnabled){
            Button enable=Ui.soft(this,"开启手机配置",()->{configEnabled=true;configGaveUp=false;renderMineQr();});
            box.addView(enable);box.addView(Ui.label(this,"仅可信 Wi-Fi · 10 分钟有效",11,Ui.MUTED));
            box.post(this::fitMineQr);
            return;
        }
        String address=configAddress;
        if(address==null){
            TextView hint=Ui.label(this,configStarting?"正在准备扫码页…":"配置页不可用，点这里重试",12,Ui.MUTED);
            hint.setGravity(Gravity.CENTER_HORIZONTAL);
            hint.setFocusable(true);
            hint.setOnClickListener(v->{configGaveUp=false;configProblem=null;configStarting=false;mine();});
            box.addView(hint);
            ensureConfigServer();
            return;
        }
        // 位图按 420dp 出，缩放交给 FIT_CENTER：边长要等左列量完才知道，重画一张太贵
        Bitmap code=QrCode.bitmap(address,Ui.dp(this,420));
        if(code==null){
            box.addView(Ui.label(this,"二维码生成失败，地址 "+address,11,Ui.MUTED));
            return;
        }
        int side=Ui.dp(this,150);
        ImageView image=new ImageView(this);
        image.setImageBitmap(code);
        image.setScaleType(ImageView.ScaleType.FIT_CENTER);
        image.setBackground(Ui.qrFocus(this));
        int pad=Ui.dp(this,6);
        image.setPadding(pad,pad,pad,pad);
        Ui.focusable(image,this);
        image.setClickable(true);
        image.setContentDescription("扫码改配置：打开放大二维码");
        image.setOnClickListener(v->showQrDialog(address));
        box.addView(image,new LinearLayout.LayoutParams(side,side));
        box.addView(Ui.soft(this,"关闭手机配置",()->{stopConfigServer();renderMineQr();}));
        box.post(this::fitMineQr);
    }
    /** 二维码撑成左列高矮：顶部对齐「我的放映厅」，底部对齐统计行 */
    private void fitMineQr(){
        View left=mineTopLeft;LinearLayout box=mineQrBox;
        if(left==null||box==null||isFinishing()||isDestroyed())return;
        int side=left.getHeight();
        if(side<=0){
            if(mineQrFitPass++<6)left.post(this::fitMineQr);
            return;
        }
        boolean changed=false;
        View child=box.getChildAt(0);
        if(child instanceof ImageView){
            ViewGroup.LayoutParams lp=child.getLayoutParams();
            if(Math.abs(lp.width-side)>2||Math.abs(lp.height-side)>2){
                lp.width=side;lp.height=side;child.setLayoutParams(lp);changed=true;
            }
        }
        ViewGroup.LayoutParams blp=box.getLayoutParams();
        if(blp!=null&&Math.abs(blp.width-side)>2){blp.width=side;box.setLayoutParams(blp);changed=true;}
        // 二维码变宽会把左列挤窄，左列高度可能跟着变：再校一轮。挡住来回抖动，最多 6 轮
        if(changed&&mineQrFitPass++<6)box.post(this::fitMineQr);
    }
    private void recommendSettings(){UiDialog.list(this,"首页片单来源",new String[]{"豆瓣热门（失败时使用片源）","仅使用已启用的片源"},store.object("preferences").optString("discover","douban").equals("cms")?1:0,n->{try{JSONObject preferences=store.object("preferences");preferences.put("discover",n==0?"douban":"cms");store.putObject("preferences",preferences);for(String type:new String[]{"movie","tv"})for(String tag:new String[]{"热门","最新","经典","豆瓣高分","华语","欧美","动画","国产剧","美剧","韩剧","日剧","综艺","纪录片"})store.remove(Discover.key(type,tag));home();}catch(Exception e){Ui.message(this,error(e));}});}
    /** 「我的」页里「首页推荐栏目」的副标题：列出前几个栏目名 */
    private String categorySummary(){
        List<DoubanCategories.Cat> cats=DoubanCategories.list(store);
        StringBuilder text=new StringBuilder();
        for(int n=0;n<cats.size()&&n<3;n++){if(n>0)text.append("、");text.append(cats.get(n).name);}
        if(cats.size()>3)text.append(" 等 "+cats.size()+" 栏");
        return "首页展示："+text+"（可增删改）";
    }
    /** 关掉旧弹框后按最新栏目列表重开：不在按钮回调里直接叠弹框，post 到下一轮消息队列 */
    private void reopenCategories(){
        new Handler(Looper.getMainLooper()).post(()->{if(!isFinishing()&&!isDestroyed())categorySettings();});
    }
    /** 首页推荐栏目管理：列出当前栏目，可添加、上移、下移、编辑、删除、恢复默认 */
    private void categorySettings(){
        if(isFinishing()||isDestroyed())return;
        if(categoryDialog!=null&&categoryDialog.isShowing())categoryDialog.dismiss();
        if(categorySubtitle!=null)categorySubtitle.setText(categorySummary());
        List<DoubanCategories.Cat> cats=DoubanCategories.list(store);
        LinearLayout body=Ui.column(this);
        body.addView(Ui.label(this,"首页按下面这些栏目展示豆瓣推荐，最多 "+DoubanCategories.MAX+" 栏。自定义后每个栏目可改名、换类型或换标签；恢复默认回到「热门电影」「热播剧集」。",12,Ui.MUTED));
        body.addView(Ui.gap(this,8));
        LinearLayout tools=Ui.row(this);
        tools.addView(Ui.primary(this,"添加栏目",()->editCategory(-1)));
        tools.addView(Ui.soft(this,"恢复默认",()->UiDialog.confirm(this,"恢复默认栏目？","首页将回到「热门电影」和「热播剧集」两栏。","取消","恢复默认",()->{DoubanCategories.reset(store);categorySubtitle.setText(categorySummary());categorySettings();})));
        HorizontalScrollView toolScroll=new HorizontalScrollView(this);toolScroll.setHorizontalScrollBarEnabled(false);toolScroll.addView(tools);
        body.addView(toolScroll);
        body.addView(Ui.gap(this,8));
        LinearLayout rows=Ui.column(this);
        View firstFocus=null;
        for(int n=0;n<cats.size();n++){
            final int index=n;
            final DoubanCategories.Cat cat=cats.get(n);
            // 每家栏目占两行：上行「名称 + 类型/标签」，下行放操作按钮 —— 手机窄屏上四个按钮也不会把栏目名挤没
            LinearLayout row=Ui.column(this);
            LinearLayout words=Ui.row(this);
            TextView title=Ui.label(this,cat.name,15,Ui.TEXT);title.setSingleLine(true);title.setEllipsize(android.text.TextUtils.TruncateAt.END);
            words.addView(title,new LinearLayout.LayoutParams(0,-2,1));
            words.addView(Ui.label(this,(cat.type.equals("tv")?"剧集":"电影")+" · 标签「"+cat.tag+"」",12,Ui.MUTED));
            row.addView(words);
            LinearLayout acts=Ui.row(this);
            if(n>0){Button up=Ui.soft(this,"上移",()->moveCategory(index,-1));up.setContentDescription("上移栏目 "+cat.name);acts.addView(up);}
            if(n<cats.size()-1){Button down=Ui.soft(this,"下移",()->moveCategory(index,1));down.setContentDescription("下移栏目 "+cat.name);acts.addView(down);}
            Button edit=Ui.soft(this,"编辑",()->editCategory(index));edit.setContentDescription("编辑栏目 "+cat.name);acts.addView(edit);
            Button delete=Ui.soft(this,"删除",()->UiDialog.confirm(this,"删除栏目「"+cat.name+"」？","只是首页不再展示这一栏，不影响任何片源。","取消","删除",()->{List<DoubanCategories.Cat> next=new ArrayList<>(DoubanCategories.list(store));if(index<next.size())next.remove(index);try{DoubanCategories.save(store,next);}catch(Exception ignored){}categorySubtitle.setText(categorySummary());categorySettings();}));delete.setContentDescription("删除栏目 "+cat.name);acts.addView(delete);
            row.addView(acts);
            if(firstFocus==null)firstFocus=edit;
            rows.addView(row);rows.addView(Ui.gap(this,6));
        }
        ScrollView scroll=new ScrollView(this);scroll.setClipToPadding(false);scroll.addView(rows);
        int rowHeight=Ui.dp(this,100),wanted=Ui.dp(this,Ui.tv(this)?420:300);
        int height=Math.min(wanted,rowHeight*Math.max(cats.size(),1)+Ui.dp(this,8));
        body.addView(scroll,new LinearLayout.LayoutParams(-1,height));
        Dialog dialog=UiDialog.custom(this,"首页推荐栏目",body,null,null);
        categoryDialog=dialog;
        // 默认焦点落在第一栏的「编辑」，而不是最下方的「关闭」：遥控器少按好几下
        if(firstFocus!=null)firstFocus.requestFocus();
    }
    private void moveCategory(int index,int delta){
        List<DoubanCategories.Cat> cats=new ArrayList<>(DoubanCategories.list(store));
        int to=index+delta;
        if(index<0||index>=cats.size()||to<0||to>=cats.size())return;
        Collections.swap(cats,index,to);
        try{DoubanCategories.save(store,cats);}catch(Exception ignored){}
        reopenCategories();
    }
    /** 添加（at<0）或编辑第 at 栏：名称 + 电影/剧集 + 豆瓣标签；常用标签点一下就填进输入框 */
    private void editCategory(int at){
        List<DoubanCategories.Cat> cats=DoubanCategories.list(store);
        final DoubanCategories.Cat old=at>=0&&at<cats.size()?cats.get(at):null;
        if(at<0&&cats.size()>=DoubanCategories.MAX){Ui.message(this,"最多 "+DoubanCategories.MAX+" 个栏目，先删掉不用的再添加");return;}
        LinearLayout fields=Ui.column(this);int p=Ui.dp(this,18);fields.setPadding(p,p,p,p);
        EditText name=Ui.input(this,"栏目名称，如：高分悬疑");
        name.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(DoubanCategories.MAX_NAME)});
        EditText tag=Ui.input(this,"豆瓣标签，如：热门、悬疑、日剧");
        tag.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(DoubanCategories.MAX_TAG)});
        final String[] type={old!=null?old.type:"movie"};
        fields.addView(Ui.label(this,"名称",13,Ui.MUTED));fields.addView(Ui.gap(this,6));fields.addView(name);fields.addView(Ui.gap(this,10));
        fields.addView(Ui.label(this,"类型",13,Ui.MUTED));fields.addView(Ui.gap(this,6));
        final LinearLayout typeRow=Ui.row(this);
        typeRow.addView(Ui.chipOutline(this,"电影",type[0].equals("movie"),()->{type[0]="movie";markChip(typeRow,0);}));
        typeRow.addView(Ui.chipOutline(this,"剧集",type[0].equals("tv"),()->{type[0]="tv";markChip(typeRow,1);}));
        fields.addView(typeRow);fields.addView(Ui.gap(this,10));
        fields.addView(Ui.label(this,"豆瓣标签",13,Ui.MUTED));fields.addView(Ui.gap(this,6));fields.addView(tag);fields.addView(Ui.gap(this,10));
        fields.addView(Ui.label(this,"常用标签（点一下填进标签框）",12,Ui.MUTED));fields.addView(Ui.gap(this,6));
        LinearLayout chips=Ui.row(this);
        Set<String> presets=new LinkedHashSet<>();presets.addAll(Arrays.asList(DoubanCategories.MOVIE_TAGS));presets.addAll(Arrays.asList(DoubanCategories.TV_TAGS));
        for(final String preset:presets)chips.addView(Ui.chipOutline(this,preset,false,()->tag.setText(preset)));
        HorizontalScrollView chipScroll=new HorizontalScrollView(this);chipScroll.setHorizontalScrollBarEnabled(false);chipScroll.addView(chips);
        fields.addView(chipScroll);
        if(old!=null){name.setText(old.name);tag.setText(old.tag);}
        Dialog form=UiDialog.form(this,at<0?"添加栏目":"编辑栏目",fields,"取消","保存",()->{
            String newName=name.getText().toString().trim(),newTag=tag.getText().toString().trim();
            if(newName.isEmpty()){name.setError("请输入栏目名称");return false;}
            if(newTag.isEmpty()){tag.setError("请输入豆瓣标签");return false;}
            List<DoubanCategories.Cat> next=new ArrayList<>(DoubanCategories.list(store));
            boolean replaced=false;
            if(old!=null)for(int n=0;n<next.size();n++){
                DoubanCategories.Cat current=next.get(n);
                if(current.id.equals(old.id)){next.set(n,new DoubanCategories.Cat(old.id,newName,type[0],newTag));replaced=true;break;}
            }
            if(!replaced){if(old!=null)return false;next.add(new DoubanCategories.Cat("",newName,type[0],newTag));}
            try{DoubanCategories.save(store,next);}catch(Exception e){Ui.message(this,error(e));return false;}
            if(categorySubtitle!=null)categorySubtitle.setText(categorySummary());
            return true;
        });
        // 无论保存还是取消，表单关掉后都把栏目列表按最新内容重新摆出来
        form.setOnDismissListener(d->{if(!isFinishing()&&!isDestroyed())reopenCategories();});
    }
    private void privacy(){LinearLayout body=Ui.column(this);Ui.padding(body,4);body.addView(Ui.label(this,"源配置、收藏、观看记录和搜索历史保存在设备本地。应用不设置账号，不收集遥测，也没有内置广告。搜索、推荐、封面和播放请求会直接发送到你配置的源及推荐服务。\n\n推荐使用豆瓣接口，失败时尝试已配置的 CMS 源；图片会缓存到应用私有目录。配置导出由你选择文件位置，卸载应用会删除本地数据。\n\n本项目基于 LibreSpark/LibreTV，按 AGPL-3.0-or-later 提供源码。Media3 使用 Apache-2.0；兼容版 CA 数据使用 MPL-2.0。",14,Ui.MUTED));UiDialog.custom(this,"隐私与开源",body,"完整许可",()->{try(InputStream in=getAssets().open("LICENSE.txt");ByteArrayOutputStream out=new ByteArrayOutputStream()){byte[] b=new byte[4096];int read;while((read=in.read(b))!=-1)out.write(b,0,read);LinearLayout text=Ui.column(this);text.addView(Ui.label(this,out.toString("UTF-8"),12,Ui.MUTED));UiDialog.custom(this,"开源许可",text,null,null);}catch(Exception e){Ui.message(this,"许可见源码仓库");}});}
    private void reset(String next){
        // 换页时把搜索框上的手机输入二维码一并收掉：它的定位是相对当前搜索框算的，留着就错位了
        hideSearchQr();
        // 配置服务只为「我的」页二维码或搜索框打字二维码而开：切走就关，别在后台白占端口
        if(!next.equals("my"))stopConfigServer();
        // 先把当前页的视觉状态存下来 —— 无论这次是切换页面还是原地重建
        saveSnapshot();
        sourceFocus.clear();
        generation++;
        // 遍历期间配置服务的请求线程可能正在 add（浏览器点了「同步订阅」），
        // 必须整段加锁，否则取消任务这行会抛 ConcurrentModificationException
        synchronized(tasks){for(Future<?> task:tasks)task.cancel(true);tasks.clear();}
        // 记下当前界面：万一这一步之后崩了，崩溃日志里就能看出用户在哪一屏
        LibreTvApplication.scene="page:"+next;
        page=next;content.removeAllViews();items.clear();shown.clear();grouped.clear();list=null;query=null;searchFieldView=null;searchAction=null;searchTip=null;mineQrBox=null;mineTopLeft=null;mineQrFitPass=0;emptyTitle=null;emptyHint=null;group="全部分组";mainScroll=null;status.setText("");vodHeader=null;recentSearchBox=null;
        // 上一页没落成的焦点恢复不能跨页生效
        pendingFocus=null;pendingListFocus=-1;
        String selected=next.equals("live")?"live":next.equals("vod")||next.startsWith("catalog")?"vod":next.equals("home")?"home":"my";for(Map.Entry<String,Button> nav:navigation.entrySet())Ui.selectNav(nav.getValue(),nav.getKey().equals(selected));
        // 只有二级页面才显示顶栏：一级页面（首页 / 点播 / 直播 / 我的）是主导航，
        // 顶栏留着只会占掉一整行高度，把内容挤到首屏之外。
        // 源管理的入口在「我的」里，顶栏不再重复放一个。
        boolean primary=next.equals("home")||next.equals("vod")||next.equals("live")||next.equals("my");
        if(headerView!=null)headerView.setVisibility(primary?View.GONE:View.VISIBLE);
        if(pageTitle!=null)pageTitle.setText(primary?"":titleFor(next));
        if(backButton!=null)backButton.setVisibility(primary?View.GONE:View.VISIBLE);
        // 页面搭好后把滚动位置、搜索词、焦点位置还原回去
        final int snapshotGeneration=generation;
        content.post(()->{if(current(snapshotGeneration))restoreSnapshot();});
    }
    /** 二级页面的顶栏标题：一级页面没有顶栏，这里只管二级 */
    private String titleFor(String key){
        if(key.startsWith("catalog:"))return key.startsWith("catalog:tv")?"发现剧集":"发现电影";
        if(key.equals("favorites"))return "我的收藏";
        if(key.equals("history"))return "观看记录";
        if(key.equals("sources"))return "源管理";
        if(key.equals("subs"))return "订阅管理";
        return "静观 TV";
    }
    private void searchBox(String hint,Runnable action){
        query=Ui.input(this,hint);query.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        searchFieldView=Ui.searchField(this,hint,query,action);
        content.addView(searchFieldView);
        // 搜索框和下面的内容之间留一段空白：贴着排会显得挤成一团
        content.addView(Ui.gap(this,16));
        searchAction=action;
        // 电视上用遥控器打片名要按几十下方向键：搜索框一拿到焦点就在右侧挂个二维码，
        // 手机上打完词发回来（页面上那个「在电视上搜索」直接触发的就是 action）。
        // 手机端自己就有键盘，不挂；检测到过触控操作的设备也不挂。
        if(Ui.tv(this))query.post(this::syncSearchTip);
    }

    /**
     * 手机网页把词发回来了。
     *
     * 电视此刻可能已经离开搜索页（手机上打完字再抬头，页面早换了），
     * 那就先切到点播的搜索页，再填词、再跑这一页的搜索动作，
     * 最后把焦点交到结果列表上 —— 不然焦点还留在搜索框里，一个方向键就要重新打字。
     */
    // ================= 搜索框上的「手机输入」二维码 =================

    /**
     * 焦点进出搜索区时同步那张二维码。
     *
     * 用视图树的焦点变化来判断，而不是只盯输入框：搜索框这一条里还有
     * 「清除 ×」和「放大镜」两个可聚焦控件，它们也是搜索框的一部分，
     * 焦点停在它们身上时二维码不该闪掉。hasFocus() 递归子控件，正好是这个语义。
     */
    private void syncSearchTip(){
        if(!Ui.tv(this)||isFinishing()||isDestroyed())return;
        View field=searchFieldView;
        // 检测到过触控操作后就不再挂扫码卡片：能直接点屏幕打字，不需要扫码
        if(field!=null&&field.hasFocus()&&!LibreTvApplication.touchUsed(this)){
            if(searchTip==null)showSearchQr(field);
        }else{
            boolean visible=searchTip!=null;
            hideSearchQr();
            // 服务可能只是为这张二维码开的：焦点走了就关掉；「我的」页那张常驻码还要用，别关
            if(visible&&!page.equals("my"))stopConfigServer();
        }
    }

    /**
     * 把二维码卡片浮在搜索框正下方。
     *
     * 只往 android.R.id.content 这层 FrameLayout 上叠一张卡片，现有布局一个都不动；
     * 整层（连同卡片里的图文）都不参与焦点，遥控器怎么按都进不来，
     * 焦点始终留在搜索框里。
     */
    private void showSearchQr(View anchor){
        if(searchTip!=null||isFinishing()||isDestroyed()||anchor==null||LibreTvApplication.touchUsed(this))return;
        ViewGroup host=(ViewGroup)findViewById(android.R.id.content);
        if(host==null)return;
        LinearLayout card=Ui.column(this);
        card.setPadding(Ui.dp(this,10),Ui.dp(this,10),Ui.dp(this,10),Ui.dp(this,10));
        card.setBackground(Ui.shape(Ui.ACCENT_SOFT,Ui.LINE));
        card.setFocusable(false);card.setFocusableInTouchMode(false);card.setClickable(false);
        card.setDescendantFocusability(ViewGroup.FOCUS_BLOCK_DESCENDANTS);
        FrameLayout layer=new FrameLayout(this);
        layer.setFocusable(false);layer.setFocusableInTouchMode(false);layer.setClickable(false);
        layer.setDescendantFocusability(ViewGroup.FOCUS_BLOCK_DESCENDANTS);
        layer.addView(card,new FrameLayout.LayoutParams(-2,-2));
        host.addView(layer,new FrameLayout.LayoutParams(-1,-1));
        searchTip=card;
        // 上一次彻底失败过（configGaveUp）就再给一次机会：用户重新把焦点挪回来，说明还想用
        if(configAddress==null&&configGaveUp){configGaveUp=false;configProblem=null;configStarting=false;}
        // 先把服务点着（启动是异步的），再画内容 —— 地址到了自己补一遍
        ensureConfigServer();
        renderSearchTip();
    }

    private void hideSearchQr(){
        LinearLayout tip=searchTip;
        searchTip=null;
        if(tip!=null&&tip.getParent() instanceof ViewGroup)((ViewGroup)tip.getParent()).removeView(tip);
    }

    /** 画卡片内容：拿不到地址时先给一句「正在准备」，随后自动补 */
    private void renderSearchTip(){
        final LinearLayout card=searchTip;
        if(card==null)return;
        boolean tv=Ui.tv(this);
        card.removeAllViews();
        card.addView(Ui.label(this,"在手机上输入片名",tv?17:15,Ui.ACCENT_DEEP));
        card.addView(Ui.gap(this,4));
        if(configAddress==null){
            card.addView(Ui.label(this,configStarting?"正在准备扫码页…":(configProblem==null?"扫码页暂不可用":configProblem),12,Ui.MUTED));
            card.addView(Ui.gap(this,4));
            card.addView(Ui.label(this,"仅在可信的同一个 Wi-Fi 下使用",11,Ui.FAINT));
            positionSearchTip();
            // 服务是异步启动的，几百毫秒后再补一次；失败就停手，不无限重试
            card.postDelayed(()->{
                if(searchTip!=card)return;
                if(configAddress!=null||configStarting)renderSearchTip();
            },500);
            return;
        }
        int size=Ui.dp(this,tv?240:160);
        Bitmap code=QrCode.bitmap(configAddress,size);
        if(code!=null){
            ImageView image=new ImageView(this);
            image.setImageBitmap(code);
            image.setScaleType(ImageView.ScaleType.FIT_CENTER);
            image.setBackgroundColor(0xFFFFFFFF);
            int pad=Ui.dp(this,8);
            image.setPadding(pad,pad,pad,pad);
            image.setFocusable(false);
            LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(size+pad*2,size+pad*2);
            lp.gravity=Gravity.CENTER_HORIZONTAL;
            card.addView(image,lp);
            card.addView(Ui.gap(this,8));
        }
        TextView link=Ui.label(this,"仅限可信 Wi-Fi · 10 分钟有效",13,Ui.TEXT);
        link.setGravity(Gravity.CENTER_HORIZONTAL);
        link.setSingleLine(true);
        link.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        link.setFocusable(false);
        card.addView(link);
        card.addView(Ui.gap(this,3));
        TextView hint=Ui.label(this,"手机扫码打字，电视自动搜索",12,Ui.MUTED);
        hint.setGravity(Gravity.CENTER_HORIZONTAL);
        card.addView(hint);
        positionSearchTip();
    }

    /**
     * 摆放卡片：贴在页面最右侧、搜索框正下方。
     *
     * 靠右而不是居中 —— 居中会正好压在「热门电影」那一排海报上，
     * 右侧那条竖带（顶栏、状态栏都在右边）本来就空，不挡任何东西。
     * 下边放不下就翻到搜索框上方，上下都不出屏。
     */
    private void positionSearchTip(){
        final LinearLayout card=searchTip;
        View anchor=searchFieldView;
        if(card==null||anchor==null)return;
        ViewGroup host=(ViewGroup)findViewById(android.R.id.content);
        if(host==null||host.getWidth()==0)return;
        boolean tv=Ui.tv(this);
        int cardW=Ui.dp(this,tv?300:260);
        card.measure(View.MeasureSpec.makeMeasureSpec(cardW,View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0,View.MeasureSpec.UNSPECIFIED));
        int cardH=card.getMeasuredHeight();
        int[] a=new int[2],h=new int[2];
        anchor.getLocationOnScreen(a);
        host.getLocationOnScreen(h);
        int anchorTop=a[1]-h[1],anchorH=anchor.getHeight();
        int gap=Ui.dp(this,10),pad=Ui.dp(this,12);
        // 右边距跟内容列一致，卡片右缘正好压在搜索框右缘上
        int right=Ui.dp(this,tv?28:16);
        int left=Math.max(pad,host.getWidth()-cardW-right);
        int top=anchorTop+anchorH+gap;
        if(top+cardH>host.getHeight()-pad)top=Math.max(pad,anchorTop-cardH-gap);
        FrameLayout.LayoutParams lp=new FrameLayout.LayoutParams(cardW,cardH);
        lp.setMargins(left,top,0,0);
        card.setLayoutParams(lp);
    }

    private void onTypedFromPhone(String text){
        if(isFinishing()||isDestroyed())return;
        hideSearchQr();
        if(query==null||searchAction==null){Snapshot s=snapshots.get("vod");if(s!=null)s.term="";vod();}
        if(query==null)return;
        query.setText(text);
        query.setSelection(text.length());
        Runnable action=searchAction;
        if(action==null)return;
        action.run();
        if(list!=null)list.requestFocus();
        status.setText("已从网页收到："+text);
    }

    /**
     * 刷新列表，并保住滚动位置。
     *
     * 搜索时每个源到达都会触发一次刷新，而原生 ListView/GridView 在
     * notifyDataSetChanged 之后会把列表弹回顶部——用户刚看到第 5 条结果，
     * 下一个源一回来就被甩回第一屏。记录首行位置再还原即可避免。
     * （原生 Adapter 没有 notifyItemRangeInserted 这类局部刷新 API，
     *   那是 RecyclerView 才有的；这里靠增量聚合 + 视图复用把整表刷新的代价压下来。）
     */
    private void refresh(){
        if(list==null)return;
        int position=list.getFirstVisiblePosition(),offset=list.getTop();
        ((BaseAdapter)list.getAdapter()).notifyDataSetChanged();
        if(position>0)list.post(()->list.setSelectionFromTop(position,offset));
        applyPendingListFocus();
    }
    /**
     * 数据到位后把列表焦点落回上次那一项。
     *
     * 只接管「焦点还停在搜索框 / 没有焦点」的情况：用户已经开始用方向键看结果了，
     * 这时候再把焦点拽回旧位置就是打扰。
     */
    private void applyPendingListFocus(){
        int target=pendingListFocus;
        if(target<0||list==null||list.getCount()<=target)return;
        View now=getWindow().getDecorView().findFocus();
        if(now!=null&&now!=query&&!list.hasFocus()){pendingListFocus=-1;return;}
        pendingListFocus=-1;
        list.setSelection(target);
        list.requestFocus();
    }
    /** 内容可用宽度（dp）：扣掉侧栏或页面内边距，给网格算列数 */
    private int gridWidth(){
        int screen=(int)(getResources().getDisplayMetrics().widthPixels/getResources().getDisplayMetrics().density);
        return screen-(Ui.tv(this)?210:(Ui.tablet(this)?144:32));
    }
    /** 网格遥控器按键：确认键在「抬起」时触发（避免抬起漏给新页面），菜单键打开条目菜单 */
    private void bindGridKeys(final PosterGrid grid){
        grid.setOnKeyListener((v,key,event)->{int p=grid.getSelectedItemPosition();if(p<0||p>=shown.size())return false;if(key==KeyEvent.KEYCODE_DPAD_CENTER||key==KeyEvent.KEYCODE_ENTER||key==KeyEvent.KEYCODE_NUMPAD_ENTER){int action=event.getAction();
            // 点击放在按键「抬起」时做，不能放在按下时。
            //
            // 按下时就打开详情页的话，同一个按键的抬起事件会被漏给新打开的页面 ——
            // 新页面里当前带焦点的控件会因此被"顺手"点一下（以前落在返回箭头上，
            // 表现为详情页一开就自己关掉；落在播放键上就变成一开就自动播放）。
            // 抬起事件被本页吃掉，漏给新页面的就只剩一次干净的按下。
            if(action==KeyEvent.ACTION_DOWN){gridPressed=false;return true;}
            if(action==KeyEvent.ACTION_UP&&!event.isCanceled()&&!gridPressed){gridPressed=true;grid.performItemClick(grid.getSelectedView(),p,grid.getAdapter().getItemId(p));}
            return true;}if(key==KeyEvent.KEYCODE_MENU){if(event.getAction()==KeyEvent.ACTION_UP)itemMenu(shown.get(p));return true;}return false;});
    }
    private void createGrid(){
        PosterGrid grid=new PosterGrid(this);
        int width=gridWidth();
        int columns=Math.max(3,width/(Ui.tv(this)?150:(Ui.tablet(this)?150:112)));
        grid.setNumColumns(columns);grid.setSelector(new android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT));
        grid.setHorizontalSpacing(Ui.dp(this,8));grid.setVerticalSpacing(Ui.dp(this,12));grid.setClipToPadding(false);grid.setPadding(0,Ui.dp(this,8),0,Ui.dp(this,12));
        int cardWidth=Math.max(88,(width-(columns-1)*8)/columns);
        grid.setAdapter(new BaseAdapter(){public int getCount(){return shown.size();}public Object getItem(int p){return shown.get(p);}public long getItemId(int p){return p;}
            // 复用被回收的卡片：只换内容不重建视图层级，滚动时不再反复创建 View 与触发图片加载
            public View getView(int p,View old,ViewGroup parent){Catalog.Item item=shown.get(p);View card=old instanceof LinearLayout?old:Ui.poster(MainActivity.this,item,cardWidth,()->open(item));Ui.rebindPoster(MainActivity.this,card,item,()->open(item));card.setOnClickListener(null);card.setClickable(false);card.setFocusable(false);card.setTag(Integer.valueOf(p));card.setSelected(p==grid.getSelectedItemPosition());return card;}});
        // 滚到底就自动续下一批：手机是滚到底触发，电视是选中项走到末尾触发（同步在 syncSelection 里）。
        grid.setOnScrollListener(new android.widget.AbsListView.OnScrollListener(){
            @Override public void onScroll(AbsListView view,int first,int visible,int total){if(visible>0&&first+visible>=total-3)maybeLoadMore(total-1);}
            @Override public void onScrollStateChanged(AbsListView view,int state){}});
        // GridView owns selection and activation: child click listeners bypass remote item clicks.
        grid.setOnItemClickListener((parent,v,p,id)->{if(p>=0&&p<shown.size())open(shown.get(p));});
        grid.setOnItemLongClickListener((parent,v,p,id)->{if(p>=0&&p<shown.size())itemMenu(shown.get(p));return true;});
        bindGridKeys(grid);
        list=grid;content.addView(grid,new LinearLayout.LayoutParams(-1,0,1));
        LinearLayout empty=Ui.column(this);empty.setGravity(Gravity.CENTER);Ui.padding(empty,24);
        emptyTitle=Ui.heading(this,page.equals("vod")?"想看什么，搜一下":page.equals("favorites")?"还没有收藏":page.equals("history")?"最近观看会显示在这里":"正在准备片单");
        emptyTitle.setGravity(Gravity.CENTER);empty.addView(emptyTitle);empty.addView(Ui.gap(this,12));
        emptyHint=Ui.label(this,page.equals("vod")?"输入片名后点击搜索，或从片单中挑选":"发现喜欢的故事，随时回来继续看",14,Ui.MUTED);
        emptyHint.setGravity(Gravity.CENTER);empty.addView(emptyHint);empty.addView(Ui.gap(this,18));
        if(page.equals("vod")){
            empty.addView(Ui.soft(this,vodSearchMode?"重新搜索":"重新加载",()->{if(vodSearchMode)searchVod();else loadCatalog(false);}));
        }else if(page.equals("favorites")||page.equals("history")){
            empty.addView(Ui.soft(this,"去发现",this::home));
        }
        content.addView(empty,new LinearLayout.LayoutParams(-1,0,1));grid.setEmptyView(empty);
    }
    /**
     * 影片网格。
     *
     * 遥控器在网格里移动时，动的是 GridView 自己的「选中项」，
     * 子视图既拿不到焦点、也不一定拿到选中态 —— 卡片因此没有淡青底，
     * 副标题的灰字就一直灰着，看不清自己停在哪一张。
     *
     * 所以这里在每帧排版之后，把选中位置显式写到可见卡片上（state_selected）：
     * 卡片的底色与文字色都跟着这个状态走（见 Ui.cardText）。
     */
    private final class PosterGrid extends GridView {
        PosterGrid(android.content.Context c){super(c);}
        @Override protected void dispatchDraw(android.graphics.Canvas canvas){
            super.dispatchDraw(canvas);
            syncSelection();
        }
    }
    /** 把网格的选中位置同步到可见卡片：选中卡片换淡青底，灰字换成深色字。 */
    private void syncSelection(){
        if(!(list instanceof PosterGrid))return;
        PosterGrid grid=(PosterGrid)list;
        int selected=grid.getSelectedItemPosition();
        for(int n=0;n<grid.getChildCount();n++){
            View child=grid.getChildAt(n);
            if(child==null)continue;
            // 卡片在网格里的位置：绑定时记在 tag 上
            // （getPosition 是 AdapterView 的方法，GridView 直接继承 AbsListView，没有）
            Object tag=child.getTag();
            int position=tag instanceof Integer?((Integer)tag).intValue():-1;
            boolean on=cardSelected(position,selected);
            if(child.isSelected()!=on)child.setSelected(on);
        }
        maybeLoadMore(selected);
    }
    /**
     * 卡片是不是当前选中项。
     *
     * 选中态是遥控器唯一的落点提示：卡片换上淡青底，灰字换成深色字（见 Ui.cardText）。
     * 位置对不上就一律按「没选中」处理 —— 宁可不高亮，也不能高亮错的那一张。
     */
    static boolean cardSelected(int position,int selected){return selected>=0&&position==selected;}
    /**
     * 要不要自动续下一批片单。
     *
     * 电视端：选中项走到末尾三张以内就该续（遥控器一路往下走到底即可）。
     * 手机端：滚动到底同样传末尾位置进来。
     * 非片单页（搜索结果、收藏、记录）没有分页，不参与。
     */
    static boolean shouldLoadMore(boolean catalogPage,int selected,int total){return catalogPage&&selected>=0&&total>0&&selected>=total-3;}
    /**
     * 选中项走到末尾就自动续下一批，不再让用户去点「加载更多」。
     *
     * 电视端靠选中位置触发（遥控器一路往下走到底即可），
     * 手机端靠滚动到底触发（onScroll 里调到这里）。
     */
    private void maybeLoadMore(int selected){
        if(!shouldLoadMore(isCatalogPage(),selected,shown.size()))return;
        loadCatalog(true);
    }
    /**
     * 焦点要不要交给结果网格。
     *
     * 只在电视端做 —— 手机是手指点哪儿就是哪儿，焦点落在哪不影响操作。
     * 网格已经有内容、而且焦点还没落在网格里时才交：焦点已经在网格里就别抢，
     * 否则用户翻到第几张就被拽回第一张。
     */
    static boolean shouldFocusGrid(boolean tv,boolean hasItems,boolean gridHasFocus){
        return tv&&hasItems&&!gridHasFocus;
    }
    /**
     * 把焦点交给结果网格的第一张卡片。
     *
     * 遥控器场景下焦点默认留在左侧导航栏：进到搜索页后焦点还挂在导航的「首页」按钮上，
     * 用户顺手按一次 OK 就被带回首页 —— 表现就是「点了剧集却返回了，并没有去到详情页」。
     *
     * 所以内容一就位就把焦点放到第一张卡片上，同时点亮它的选中态，
     * 用户按 OK 直接进详情页。
     */
    private void focusGrid(){
        if(!Ui.tv(this)||!(list instanceof PosterGrid))return;
        PosterGrid grid=(PosterGrid)list;
        if(shown.isEmpty())return;
        // 延后一拍再交：要等 restoreSnapshot 把页面自己的快照处理完，
        // 否则两个焦点请求会打架，最后谁生效说不准。
        grid.post(()->{
            if(isFinishing()||isDestroyed())return;
            View current=getWindow().getDecorView().findFocus();
            boolean gridHasFocus=current==grid;
            // 还没有选中项就补一个：焦点先到了、结果后到的情况，
            // 网格有焦点但没有选中项时，按 OK 什么都不会发生。
            if(grid.getSelectedItemPosition()<0)grid.setSelection(0);
            if(!shouldFocusGrid(Ui.tv(this),!shown.isEmpty(),gridHasFocus))return;
            grid.requestFocus();
        });
    }
    private void filter(){
        shown.clear();String q=query==null?"":query.getText().toString().trim().toLowerCase(Locale.ROOT);
        for(Catalog.Item item:items)if((q.isEmpty()||item.title.toLowerCase(Locale.ROOT).contains(q)||item.group.toLowerCase(Locale.ROOT).contains(q))&&(group.equals("全部分组")||group.equals(item.group))&&(!onlyAvailable||channelHealth.optJSONObject(item.url)!=null&&channelHealth.optJSONObject(item.url).optBoolean("ok")))shown.add(item);
        updateLiveEmpty();refresh();
        status.setText(onlyAvailable&&shown.isEmpty()?"暂无可连接结果，请先测活或切换订阅":(!items.isEmpty()&&shown.isEmpty()?"没有匹配的频道 · 换个关键词或筛选条件":"共 "+shown.size()+" 个频道 · 长按可管理收藏"));
    }
    private void updateLiveEmpty(){
        if(emptyTitle==null)return;
        if(items.isEmpty()){
            emptyTitle.setText("暂无直播频道");
            if(emptyHint!=null)emptyHint.setText("请先在源管理添加直播 M3U 源");
        }else{
            emptyTitle.setText("没有匹配的频道");
            if(emptyHint!=null)emptyHint.setText("换个关键词、分组，或关闭「仅可连接」再试");
        }
    }
    private List<JSONObject> sourcesOf(String type){return SourceGraph.enabled(store.array("sources"),type);}
    private void live(){
        reset("live");onlyAvailable=false;liveSources=sourcesOf("live");
        LinearLayout head=Ui.row(this);
        head.addView(Ui.heading(this,"直播频道"),new LinearLayout.LayoutParams(0,-2,1));
        head.addView(Ui.link(this,"全部测活",()->ProbeActivity.launch(this,"allChannels")));
        content.addView(head);
        content.addView(Ui.gap(this,8));
        searchBox("搜索频道或节目",this::filter);
        // 源与分组都用胶囊行，不用系统 Spinner：系统下拉是默认蓝白样式，与品牌脱节，遥控器操作也不顺手
        sourceRow=Ui.row(this);
        for(int n=0;n<liveSources.size();n++){final JSONObject source=liveSources.get(n);final int index=n;Button b=Ui.chipOutline(this,source.optString("name"),false,()->{liveSourceIndex=index;markChip(sourceRow,index);loadLive(source);});LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(-2,-2);lp.setMargins(0,0,Ui.dp(this,8),0);sourceRow.addView(b,lp);}
        if(liveSources.isEmpty())sourceRow.addView(Ui.label(this,"请先添加直播 M3U 源",13,Ui.MUTED));
        HorizontalScrollView sourceScroll=new HorizontalScrollView(this);sourceScroll.setHorizontalScrollBarEnabled(false);sourceScroll.setTag("h:liveSource");sourceScroll.addView(sourceRow);
        groupRow=Ui.row(this);HorizontalScrollView groupScroll=new HorizontalScrollView(this);groupScroll.setHorizontalScrollBarEnabled(false);groupScroll.setTag("h:liveGroup");groupScroll.addView(groupRow);
        LinearLayout pickers=Ui.column(this);pickers.addView(sourceScroll);pickers.addView(Ui.gap(this,6));pickers.addView(groupScroll);content.addView(pickers);
        content.addView(Ui.gap(this,4));
        LinearLayout tools=Ui.row(this);
        Button healthy=Ui.chipOutline(this,"仅可连接",false,()->{});
        healthy.setOnClickListener(v->{onlyAvailable=!onlyAvailable;healthy.setSelected(onlyAvailable);filter();});
        LinearLayout.LayoutParams hlp=new LinearLayout.LayoutParams(-2,-2);hlp.setMargins(0,0,Ui.dp(this,8),0);tools.addView(healthy,hlp);
        Button probe=Ui.soft(this,"测活当前列表",()->{if(!shown.isEmpty())ProbeActivity.channels(this,new ArrayList<>(shown));else Ui.toast(this,"请先载入频道");});
        LinearLayout.LayoutParams plp=new LinearLayout.LayoutParams(-2,-2);plp.setMargins(0,0,Ui.dp(this,8),0);tools.addView(probe,plp);
        HorizontalScrollView toolsScroll=new HorizontalScrollView(this);toolsScroll.setHorizontalScrollBarEnabled(false);toolsScroll.setTag("h:liveTools");toolsScroll.addView(tools);content.addView(toolsScroll);
        content.addView(Ui.gap(this,2));
        createChannelGrid();
        if(restoreLiveIndex>=0){liveSourceIndex=Math.min(restoreLiveIndex,Math.max(0,liveSources.size()-1));restoreLiveIndex=-1;}
        if(liveSourceIndex>=0&&liveSourceIndex<liveSources.size()){markChip(sourceRow,liveSourceIndex);loadLive(liveSources.get(liveSourceIndex));}
        if(liveSources.isEmpty())status.setText("源管理 → 添加 → 直播 M3U，支持手机和遥控器操作");
    }
    private void createChannelGrid(){
        PosterGrid grid=new PosterGrid(this);
        int width=gridWidth();
        int target=Ui.tv(this)?300:(Ui.tablet(this)?200:172);
        int columns=Math.max(2,width/target);
        grid.setNumColumns(columns);grid.setSelector(new android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT));
        grid.setHorizontalSpacing(Ui.dp(this,10));grid.setVerticalSpacing(Ui.dp(this,10));grid.setClipToPadding(false);grid.setPadding(0,Ui.dp(this,8),0,Ui.dp(this,12));
        grid.setAdapter(new BaseAdapter(){
            public int getCount(){return shown.size();}
            public Object getItem(int p){return shown.get(p);}
            public long getItemId(int p){return p;}
            public View getView(int p,View old,ViewGroup parent){
                Catalog.Item item=shown.get(p);
                View card=old instanceof LinearLayout?old:channelCard();
                rebindChannel(card,item);
                card.setOnClickListener(null);card.setClickable(false);card.setFocusable(false);
                card.setTag(Integer.valueOf(p));
                card.setSelected(cardSelected(p,grid.getSelectedItemPosition()));
                return card;
            }
        });
        grid.setOnScrollListener(new android.widget.AbsListView.OnScrollListener(){
            @Override public void onScroll(AbsListView view,int first,int visible,int total){}
            @Override public void onScrollStateChanged(AbsListView view,int state){}});
        grid.setOnItemClickListener((parent,v,p,id)->{if(p>=0&&p<shown.size())open(shown.get(p));});
        grid.setOnItemLongClickListener((parent,v,p,id)->{if(p>=0&&p<shown.size())itemMenu(shown.get(p));return true;});
        bindGridKeys(grid);
        list=grid;content.addView(grid,new LinearLayout.LayoutParams(-1,0,1));
        LinearLayout empty=Ui.column(this);empty.setGravity(Gravity.CENTER);Ui.padding(empty,24);
        emptyTitle=Ui.heading(this,"暂无直播频道");emptyTitle.setGravity(Gravity.CENTER);empty.addView(emptyTitle);empty.addView(Ui.gap(this,12));
        emptyHint=Ui.label(this,"请先在源管理添加直播 M3U 源",14,Ui.MUTED);emptyHint.setGravity(Gravity.CENTER);empty.addView(emptyHint);empty.addView(Ui.gap(this,18));
        empty.addView(Ui.soft(this,"源管理",this::sources));
        content.addView(empty,new LinearLayout.LayoutParams(-1,0,1));grid.setEmptyView(empty);
        updateLiveEmpty();
    }
    /** 频道卡骨架：首行字标块 + 收藏星标，下接标题与副标题（健康状态/分组） */
    private View channelCard(){
        LinearLayout card=Ui.column(this);
        card.setBackground(Ui.focus());
        card.setPadding(Ui.dp(this,12),Ui.dp(this,11),Ui.dp(this,12),Ui.dp(this,11));
        LinearLayout top=Ui.row(this);
        int size=Ui.dp(this,Ui.tv(this)?52:(Ui.tablet(this)?48:44));
        TextView abbr=Ui.label(this,"",Ui.tv(this)?16:(Ui.tablet(this)?16:17),Ui.ACCENT_DEEP);
        abbr.setTypeface(null,android.graphics.Typeface.BOLD);abbr.setGravity(Gravity.CENTER);
        abbr.setBackground(Ui.shape(Ui.ACCENT_SOFT,0));
        top.addView(abbr,new LinearLayout.LayoutParams(size,size));
        top.addView(new View(this),new LinearLayout.LayoutParams(0,1,1));
        ImageView star=new ImageView(this);
        NavIcon starIcon=new NavIcon("star",Ui.dp(this,16),Ui.RATING);starIcon.setBounds(0,0,Ui.dp(this,16),Ui.dp(this,16));
        star.setImageDrawable(starIcon);
        top.addView(star,new LinearLayout.LayoutParams(Ui.dp(this,18),Ui.dp(this,18)));
        card.addView(top,new LinearLayout.LayoutParams(-1,-2));
        TextView title=Ui.label(this,"",Ui.tv(this)?18:(Ui.tablet(this)?16:15),Ui.TEXT);
        title.setTypeface(null,android.graphics.Typeface.BOLD);title.setSingleLine(true);title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams tlp=new LinearLayout.LayoutParams(-1,-2);tlp.setMargins(0,Ui.dp(this,10),0,0);card.addView(title,tlp);
        TextView sub=Ui.label(this,"",Ui.tv(this)?14:(Ui.tablet(this)?13:12),Ui.MUTED);
        sub.setSingleLine(true);sub.setEllipsize(android.text.TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams slp=new LinearLayout.LayoutParams(-1,-2);slp.setMargins(0,Ui.dp(this,3),0,0);card.addView(sub,slp);
        return card;
    }
    private void rebindChannel(View view,Catalog.Item item){
        if(!(view instanceof LinearLayout))return;
        LinearLayout card=(LinearLayout)view;
        if(card.getChildCount()<3||!(card.getChildAt(0) instanceof LinearLayout))return;
        LinearLayout top=(LinearLayout)card.getChildAt(0);
        if(top.getChildCount()<3||!(top.getChildAt(0) instanceof TextView)||!(top.getChildAt(2) instanceof ImageView))return;
        TextView abbr=(TextView)top.getChildAt(0);
        ImageView star=(ImageView)top.getChildAt(2);
        TextView title=(TextView)card.getChildAt(1),sub=(TextView)card.getChildAt(2);
        abbr.setText(channelAbbr(item));
        title.setText(item.title);
        JSONObject health=channelHealth.optJSONObject(item.url);
        StringBuilder detail=new StringBuilder();
        if(!item.group.isEmpty())detail.append(item.group).append(" · ");
        if(health==null)detail.append("未测活");
        else if(health.optBoolean("ok"))detail.append("可连接 ").append(health.optLong("millis")).append(" ms");
        else detail.append("连接异常");
        sub.setText(detail.toString());
        star.setVisibility(store.favorite(item)?View.VISIBLE:View.GONE);
        card.setContentDescription(item.title);
    }
    /** 频道字标：去掉 CCTV 前缀后取前两个字，纯数字频道（CCTV-5+）退而取数字部分 */
    private static String channelAbbr(Catalog.Item item){
        String raw=item.title==null?"":item.title.trim();
        String stripped=raw.replaceAll("(?i)cctv[\\s\\-]*[0-9+]*","").replaceAll("[\\s·•\\-_（）()\\[\\]【】]+","");
        String source=stripped;
        if(source.isEmpty()){
            String digits=raw.replaceAll("[^0-9+]","");
            source=digits.isEmpty()?(item.group==null?"":item.group.trim()):digits;
        }
        if(source.isEmpty())return "直播";
        return source.length()<=2?source:source.substring(0,2);
    }
    /** 把胶囊行里第 index 项标成选中态 */
    private void markChip(LinearLayout row,int index){for(int n=0;n<row.getChildCount();n++)if(row.getChildAt(n) instanceof Button)((Button)row.getChildAt(n)).setSelected(n==index);}
    private void loadLive(JSONObject source){
        if(!Discover.enabled(store,"live",source.optString("url"))){live();return;}
        final int token=++generation;group="全部分组";items.clear();shown.clear();items.addAll(store.cached("playlist:"+source.optString("url")));filter();status.setText("正在更新 "+source.optString("name")+"…");
        tasks.add(workers.submit(()->{try{
            List<Catalog.Item> channels=Catalog.m3u(Net.get(source.optString("url")),source.optString("url"));if(channels.isEmpty())throw new IOException("列表没有 HTTP/HTTPS 节目，请检查是否为 M3U 地址");
            for(Catalog.Item i:channels){i.sourceName=source.optString("name");i.source=source.optString("url");}store.cache("playlist:"+source.optString("url"),channels);android.util.Log.i("LibreTV-Net","Subscription loaded: "+channels.size()+" entries");
            runOnUiThread(()->{if(!current(token)||!Discover.enabled(store,"live",source.optString("url")))return;items.clear();items.addAll(channels);LinkedHashSet<String> gs=new LinkedHashSet<>();gs.add("全部分组");for(Catalog.Item i:items)if(!i.group.isEmpty())gs.add(i.group);
                List<String> groups=new ArrayList<>(gs);group="全部分组";groupRow.removeAllViews();
                for(String value:groups){final String name=value;Button b=Ui.chipOutline(this,name,false,()->{group=name;markChip(groupRow,groups.indexOf(name));filter();});LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(-2,-2);lp.setMargins(0,0,Ui.dp(this,8),0);groupRow.addView(b,lp);}
                if(restoreGroup!=null&&!restoreGroup.isEmpty()){int at=groups.indexOf(restoreGroup);if(at>=0){markChip(groupRow,at);group=restoreGroup;}}
                restoreGroup="";filter();});
        }catch(Exception e){runOnUiThread(()->{if(current(token))status.setText(items.isEmpty()?"订阅读取失败："+error(e)+" · 可在源管理中修改或测试":"更新失败，正在展示上次缓存的频道");});}}));
    }
    private void vod(){
        // 已经在点播页就别重建 —— 重建会把刚才的搜索结果清空：
        // 用户明明看到了一屏结果，按一下左侧导航「点播」却全没了，像是应用自己退回去了。
        if("vod".equals(page)){focusGrid();return;}
        vodSearchMode=false;
        reset("vod");
        searchBox("搜索电影或剧集",this::submitSearch);
        recentSearchBox=Ui.column(this);content.addView(recentSearchBox);
        vodHeader=Ui.column(this);content.addView(vodHeader);
        createGrid();
        updateVodEmpty();
        Snapshot snap=snapshots.get("vod");
        String restore=snap==null?"":snap.term.trim();
        if(!restore.isEmpty()&&query!=null){
            query.setText(restore);
            searchVod();
        }else{
            renderVodHeader();
            catalogDone=false;catalogLoading=false;
            loadCatalog(false);
            resetVodStatus();
        }
    }
    private void submitSearch(){
        String term=query==null?"":query.getText().toString().trim();
        if(term.isEmpty()){
            if(vodSearchMode)exitSearch();else Ui.toast(this,"请输入片名");
            return;
        }
        searchVod();
    }
    /** 最近搜索条：最多 8 条胶囊，点击直接搜、长按删除；无记录时整条隐藏 */
    private void renderRecentSearches(){
        if(recentSearchBox==null)return;
        recentSearchBox.removeAllViews();
        JSONArray history=store.array("searches");
        if(history.length()==0){recentSearchBox.setVisibility(View.GONE);return;}
        recentSearchBox.setVisibility(View.VISIBLE);
        LinearLayout head=Ui.row(this);
        head.addView(Ui.label(this,"最近搜索",12,Ui.MUTED),new LinearLayout.LayoutParams(0,-2,1));
        head.addView(Ui.link(this,"清空",()->UiDialog.confirm(this,"清空全部搜索记录？","将删除 "+history.length()+" 条最近搜索记录，此操作不可撤销。","继续浏览","清空",()->{store.clearSearchHistory();renderRecentSearches();Ui.toast(this,"搜索记录已清空");})));
        recentSearchBox.addView(head);
        recentSearchBox.addView(Ui.gap(this,2));
        LinearLayout chips=Ui.row(this);
        int count=Math.min(8,history.length());
        for(int n=0;n<count;n++){
            final String term=history.optString(n);
            if(term.isEmpty())continue;
            Button chip=Ui.chipOutline(this,term,false,()->namedSearch(term));
            chip.setOnLongClickListener(v->{UiDialog.confirm(this,"删除这条搜索记录？","「"+term+"」将从最近搜索中移除。","继续浏览","删除",()->{store.removeSearchHistory(term);renderRecentSearches();Ui.toast(this,"已删除该搜索记录");});return true;});
            LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(-2,-2);lp.setMargins(0,0,Ui.dp(this,8),0);chips.addView(chip,lp);
        }
        HorizontalScrollView scroll=new HorizontalScrollView(this);scroll.setHorizontalScrollBarEnabled(false);scroll.setTag("h:searchHistory");scroll.addView(chips);
        recentSearchBox.addView(scroll);
        recentSearchBox.addView(Ui.gap(this,8));
    }
    /** 点播页顶部：搜索态显示结果栏 + 返回发现；发现态显示最近搜索 + 电影/剧集页签 + 标签片 */
    private void renderVodHeader(){
        if(vodHeader==null)return;
        vodHeader.removeAllViews();
        if(vodSearchMode){
            if(recentSearchBox!=null)recentSearchBox.setVisibility(View.GONE);
            String term=query==null?"":query.getText().toString().trim();
            LinearLayout bar=Ui.row(this);
            TextView label=Ui.label(this,"全源搜索",16,Ui.TEXT);label.setTypeface(null,android.graphics.Typeface.BOLD);
            bar.addView(label);
            TextView word=Ui.label(this,"· “"+term+"”",16,Ui.MUTED);word.setSingleLine(true);word.setEllipsize(android.text.TextUtils.TruncateAt.END);
            bar.addView(word,new LinearLayout.LayoutParams(0,-2,1));
            bar.addView(Ui.link(this,"返回发现",this::exitSearch));
            vodHeader.addView(bar);
            vodHeader.addView(Ui.gap(this,6));
            return;
        }
        if(recentSearchBox!=null){recentSearchBox.setVisibility(View.VISIBLE);renderRecentSearches();}
        LinearLayout tabs=Ui.row(this);
        tabs.addView(Ui.tabItem(this,"电影",catalogType.equals("movie"),()->switchCatalogType("movie")),new LinearLayout.LayoutParams(0,-2,1));
        tabs.addView(Ui.tabItem(this,"剧集",catalogType.equals("tv"),()->switchCatalogType("tv")),new LinearLayout.LayoutParams(0,-2,1));
        vodHeader.addView(tabs);
        vodHeader.addView(Ui.gap(this,8));
        LinearLayout tags=Ui.row(this);
        for(final String tag:tagsFor(catalogType)){
            Button chip=Ui.chipOutline(this,tag,tag.equals(catalogTag),()->switchCatalogTag(tag));
            LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(-2,-2);lp.setMargins(0,0,Ui.dp(this,8),0);tags.addView(chip,lp);
        }
        HorizontalScrollView scroll=new HorizontalScrollView(this);scroll.setHorizontalScrollBarEnabled(false);scroll.setTag("h:catalog");scroll.addView(tags);
        vodHeader.addView(scroll);
        vodHeader.addView(Ui.gap(this,2));
    }
    private void namedSearch(String name){
        if(!"vod".equals(page)){
            Snapshot s=snapshots.get("vod");if(s!=null)s.term="";
            vod();
        }
        if(query==null)return;
        query.setText(name);
        searchVod();
    }
    private void searchVod(){
        if(query==null)return;
        String term=query.getText().toString().trim();if(term.isEmpty()){Ui.toast(this,"请输入片名");return;}List<JSONObject> sources=sourcesOf("vod");if(sources.isEmpty()){Ui.message(this,"请先在源管理添加 Apple CMS 点播源");return;}
        vodSearchMode=true;renderVodHeader();
        ((android.view.inputmethod.InputMethodManager)getSystemService(INPUT_METHOD_SERVICE)).hideSoftInputFromWindow(query.getWindowToken(),0);query.clearFocus();
        synchronized(tasks){for(Future<?> task:tasks)task.cancel(true);tasks.clear();}
        store.searchHistory(term);
        if(emptyTitle!=null)emptyTitle.setText("正在全源搜索…");
        if(emptyHint!=null)emptyHint.setText("输入片名，查找所有已启用的片源");
        final int token=++generation;items.clear();shown.clear();grouped.clear();refresh();status.setText("正在搜索 "+sources.size()+" 个源…");AtomicInteger done=new AtomicInteger(),failed=new AtomicInteger(),empty=new AtomicInteger();
        for(JSONObject source:sources)tasks.add(workers.submit(()->{List<Catalog.Item> found=new ArrayList<>();String failure="";try{if(Discover.enabled(store,"vod",source.optString("url"))){found=Catalog.search(Net.get(cmsUrl(source.optString("url"),"videolist","wd",term)),source.optString("url"),source.optString("name"));if(found.isEmpty())empty.incrementAndGet();}}catch(Exception e){failed.incrementAndGet();failure=error(e);}final List<Catalog.Item> results=found;final String issue=failure;
            // 增量聚合：每个源到达时只处理它自己的结果。
            // 旧实现每来一个源就清空并重建 grouped 与 shown 全表（结果上千时是 O(源数×总数)），
            // 9 个源就能把主线程压住，电视上表现为搜索过程中界面僵住。
            runOnUiThread(()->{if(!current(token))return;int inserted=0;Set<String> enabledUrls=SourceGraph.enabledUrls(store.array("sources"),"vod");for(Catalog.Item item:results){if(!enabledUrls.contains(item.source))continue;items.add(item);String key=Catalog.titleKey(item.title);List<Catalog.Item> choices=grouped.get(key);if(choices==null){choices=new ArrayList<>();grouped.put(key,choices);choices.add(item);Catalog.Item first=Catalog.Item.from(item.json());first.remarks="1 个来源 · "+first.remarks;shown.add(first);inserted++;}else{choices.add(item);for(int n=0;n<shown.size();n++){Catalog.Item card=shown.get(n);if(key.equals(Catalog.titleKey(card.title))){Catalog.Item first=Catalog.Item.from(choices.get(0).json());first.remarks=choices.size()+" 个来源 · "+first.remarks;shown.set(n,first);break;}}}}refresh();focusGrid();int completed=done.incrementAndGet();if(completed==sources.size()&&shown.isEmpty()&&emptyTitle!=null){emptyTitle.setText(failed.get()==sources.size()?"所有点播源搜索失败":"没有找到匹配的影片");emptyHint.setText(failed.get()==sources.size()?"请在源管理测活，检查接口、搜索和样本播放诊断":"换个关键词试试，或在源管理中检查片源");}status.setText("已搜索 "+completed+"/"+sources.size()+" 个源 · "+shown.size()+" 部影片"+(failed.get()>0?" · "+failed.get()+" 个接口搜索异常":"")+(empty.get()>0?" · "+empty.get()+" 个源无结果":"")+(items.isEmpty()&&completed==sources.size()?" · 可换个关键词或检查源":""));});}));
    }
    static String cmsUrl(String base,String action,String key,String value){
        Uri uri=Uri.parse(base);Uri.Builder builder=uri.buildUpon().clearQuery();for(String name:uri.getQueryParameterNames())if(!Arrays.asList("ac","wd","ids","pg").contains(name))for(String v:uri.getQueryParameters(name))builder.appendQueryParameter(name,v);
        builder.appendQueryParameter("ac",action);if(key!=null)builder.appendQueryParameter(key,value);return builder.build().toString();
    }
    private void saved(String key){
        pushBack();reset(key);
        items.addAll(store.items(key));
        if(key.equals("history")&&!items.isEmpty()){
            LinearLayout head=Ui.row(this);
            head.addView(Ui.label(this,"共 "+items.size()+" 条观看记录",13,Ui.MUTED),new LinearLayout.LayoutParams(0,-2,1));
            head.addView(Ui.link(this,"清空记录",this::confirmClearHistory));
            content.addView(head);
        }else if(key.equals("favorites")&&!items.isEmpty()){
            content.addView(Ui.label(this,"共 "+items.size()+" 部影片与频道",13,Ui.MUTED));
            content.addView(Ui.gap(this,4));
        }
        createGrid();shown.addAll(items);refresh();focusGrid();status.setText((key.equals("history")?"最近观看，点播自动续播":"长按卡片可管理收藏")+" · "+items.size()+" 项");
    }
    /**
     * 清空全部观看记录。
     *
     * 不可逆操作，所以焦点落在「继续浏览」上 —— 遥控器按一次 OK 不该直接清空。
     */
    private void confirmClearHistory(){
        int count=store.array("history").length();
        if(count==0){Ui.toast(this,"没有可清空的观看记录");return;}
        UiDialog.confirm(this,"清空全部观看记录？","将删除 "+count+" 条观看记录及对应的续播进度，此操作不可撤销。","继续浏览","清空",()->{store.clearHistory();reloadHistory();Ui.toast(this,"观看记录已清空");});
    }
    /** 重新载入观看记录页的数据（删除/清空后调用，保持当前滚动位置） */
    private void reloadHistory(){
        items.clear();shown.clear();items.addAll(store.items("history"));shown.addAll(items);refresh();
        status.setText("最近观看，点播自动续播 · "+items.size()+" 项");
    }
    /**
     * 删除一条观看记录。
     *
     * 同样不可逆（安卓上没有撤销通道），焦点落在「继续浏览」。
     */
    private void confirmDeleteHistory(Catalog.Item item){
        UiDialog.confirm(this,"删除这条观看记录？","「"+item.title+"」将从观看记录中移除，此操作不可撤销。","继续浏览","删除",()->{
            store.removeHistory(item.url);
            // 不用 removeIf：那是 Java 8 的默认方法，Android 5.0（API 21）上没有
            dropByUrl(items,item.url);dropByUrl(shown,item.url);
            refresh();
            status.setText("最近观看，点播自动续播 · "+items.size()+" 项");
            Ui.toast(this,"已删除该记录");
        });
    }
    /** 按播放地址从列表里剔除一条（兼容 API 21，没有 removeIf） */
    private static void dropByUrl(List<Catalog.Item> list,String url){for(int n=list.size()-1;n>=0;n--)if(list.get(n).url.equals(url))list.remove(n);}
    private void open(Catalog.Item item){
        // Discovery and search cards must still refer to an enabled source when
        // the user clicks/presses OK. Explicit saved/history entries retain their
        // previous semantics: they are not automatically discarded on source changes.
        if(item.url.isEmpty()&&(page.equals("home")||page.startsWith("catalog:")||page.equals("vod"))&&!item.source.isEmpty()&&!Discover.enabled(store,"vod",item.source)){
            Ui.toast(this,"该片源已停用或删除，请重新搜索");refreshSourceGraph();return;
        }
        if(item.live&&page.equals("live")&&!item.source.isEmpty()&&!Discover.enabled(store,"live",item.source)){
            Ui.toast(this,"该直播源已停用或删除");refreshSourceGraph();return;
        }
        if(!item.url.isEmpty()){
            if(item.live&&page.equals("live")){play(new ArrayList<>(shown),Math.max(0,shown.indexOf(item)));return;}
            if(item.live){play(Collections.singletonList(item),0);return;}
            // 点播的观看记录里只存了「看过的那一集」。直接播它的话，播放页只有一集，
            // 遥控器按「下一集」只会得到「没有更多剧集」—— 从推荐/搜索进去反而有全集，
            // 因为那条路会经过详情页，详情页会重新拉一次剧集列表。
            // 这里同样按需重新拉一次，拿到全集再进播放页。
            if(!item.source.isEmpty()){openSeries(item);return;}
            play(Collections.singletonList(item),0);return;
        }
        if(item.source.isEmpty()){namedSearch(item.title);return;}
        // 搜索聚合出的同名影片把全部片源带进详情页，由详情页内的片源行直接切换，不再弹窗二次选择
        List<Catalog.Item> choices=grouped.get(Catalog.titleKey(item.title));
        if(page.equals("vod")&&choices!=null){
            List<Catalog.Item> available=new ArrayList<>();
            JSONArray graph=store.array("sources");
            for(Catalog.Item choice:choices)if(SourceGraph.enabled(graph,"vod",choice.source))available.add(choice);
            if(available.isEmpty()){Ui.toast(this,"匹配的片源已不再启用，请重新搜索");refreshSourceGraph();return;}
            detail(available.get(0),available);
        }else detail(item,null);
    }
    /**
     * 从观看记录打开一部剧：立即带着「看过的那一集」进入播放页开播，
     * 全集列表交给播放页在后台补全（补全后标题集数、下一集与选集自动可用）。
     *
     * 以前是在首页先把整部剧的剧集列表拉完再进播放页：源响应慢时按完 OK
     * 要等好几秒才有反应，看起来像没点上；现在卡片一点立刻进播放页。
     */
    private void openSeries(Catalog.Item item){
        Playback.open(this,Collections.singletonList(item),0,true);
    }
    private void detail(Catalog.Item item){detail(item,null);}
    private void detail(Catalog.Item item,List<Catalog.Item> choices){
        Intent intent=new Intent(this,DetailActivity.class).putExtra("item",item.json().toString());
        if(choices!=null&&choices.size()>1){JSONArray array=new JSONArray();for(Catalog.Item choice:choices)array.put(choice.json());intent.putExtra("choices",array.toString());}
        startActivity(intent);
    }
    private void episodeList(String title,List<Catalog.Item> episodes){String[] labels=new String[episodes.size()];for(int n=0;n<labels.length;n++)labels[n]=episodes.get(n).title;UiDialog.list(this,title+" · 选集",labels,-1,p->play(episodes,p));}
    private void play(List<Catalog.Item> media,int at){Playback.open(this,media,at);}
    private void itemMenu(Catalog.Item item){if(item.source.isEmpty()&&item.url.isEmpty()){open(item);return;}
        // 观看记录页多一个「删除此记录」：长按卡片或按遥控器菜单键都能调出这个菜单
        if(page.equals("history")){
            UiDialog.list(this,item.title,new String[]{"打开",store.favorite(item)?"取消收藏":"加入收藏","删除此记录"},-1,n->{
                if(n==0)open(item);
                else if(n==1){store.toggleFavorite(item);Ui.toast(this,"收藏已更新");refresh();}
                else confirmDeleteHistory(item);});
            return;
        }
        UiDialog.list(this,item.title,new String[]{"打开",store.favorite(item)?"取消收藏":"加入收藏"},-1,n->{if(n==0)open(item);else{store.toggleFavorite(item);Ui.toast(this,"收藏已更新");if(page.equals("favorites"))saved("favorites");else refresh();}});}
    @Override public boolean dispatchKeyEvent(KeyEvent event){
        // Intercept only directional remote/keyboard events on this screen.
        // ScrollView's default geometric focus search can stop at an invisible
        // container or scroll without selecting the corresponding next button.
        int key=event.getKeyCode();
        if(event.getAction()==KeyEvent.ACTION_UP&&handledSourceDirections.remove(key))return true;
        if(page.equals("sources")&&event.getAction()==KeyEvent.ACTION_DOWN){
            View focus=getCurrentFocus();
            boolean tv=Ui.tv(this);
            if(sourceFocus.move(focus,key,tv?navigation.get("my"):null,backButton,tv&&navigation.containsValue(focus))){
                pendingFocus=null;pendingListFocus=-1;
                handledSourceDirections.add(key);
                return true;
            }
        }
        return super.dispatchKeyEvent(event);
    }
    @Override public boolean onKeyDown(int key,KeyEvent e){
        // 用户自己开始按键了：等异步内容渲染再恢复的那个焦点别再抢了
        if(key!=KeyEvent.KEYCODE_BACK){pendingFocus=null;pendingListFocus=-1;}
        if(key==KeyEvent.KEYCODE_MENU){
            // 已经翻到半截时，菜单键先干「回到顶部」这件事；到顶了才轮到列表项的收藏菜单
            if(returnToTop())return true;
            if(list!=null&&list.getSelectedItemPosition()>=0&&list.getSelectedItemPosition()<shown.size()){itemMenu(shown.get(list.getSelectedItemPosition()));return true;}
        }
        return super.onKeyDown(key,e);
    }
    /**
     * 拉取官方片源清单并与本地源合并。
     *
     * manual=true 时由用户点击触发，给出明确结果提示；
     * manual=false 时为启动时的静默同步：失败不打扰用户，本地源保持原样。
     * 同步成功后若停在源管理页则刷新列表，让用户立刻看到新增的源。
     */
    private void syncOfficialSources(boolean manual){
        // 启动时的静默同步按间隔限流：距上次成功不足 6 小时就不再打网络
        if(!manual&&!OfficialSources.due(store,System.currentTimeMillis()))return;
        if(manual)Ui.toast(this,"正在获取官方源…");
        tasks.add(workers.submit(()->{
            String failure="";int added=0,updated=0,total=0;
            try{
                List<JSONObject> incoming=OfficialSources.parse(OfficialSources.fetch());
                synchronized(SOURCES_LOCK){
                    JSONArray local=store.array("sources");
                    OfficialSources.Result result=OfficialSources.merge(local,incoming,OfficialSources.readDismissed(store));
                    store.put("sources",local);
                    OfficialSources.markSynced(store,System.currentTimeMillis());
                    added=result.added;updated=result.updated;total=result.total;
                }
            }catch(Exception e){failure=error(e);}
            final String issue=failure;final int fresh=added,changed=updated,count=total;
            runOnUiThread(()->{
                if(issue!=null&&!issue.isEmpty()){
                    if(manual)Ui.message(this,"获取官方源失败："+issue+"\n本地已配置的源不受影响。");
                    else android.util.Log.w("LibreTV-Sources","官方源同步失败："+issue);
                    return;
                }
                if(manual)Ui.message(this,count+" 个源可用"+(fresh>0?"，新增 "+fresh+" 个":"")+(changed>0?"，更新 "+changed+" 个":""));
                if(page.equals("sources"))sources();
            });
        }));
    }
    // ================= 局域网配置服务 =================

    /**
     * 浏览器端提交的指令都在这里落地。
     *
     * 跑在服务器的请求线程上，所以只碰 store 和 workers，不直接碰 View；
     * 界面重建交给 onChanged() 里的 runOnUiThread。
     */
    private final ConfigServer.Host configHost=new ConfigServer.Host(){
        /** 手机输入页提交的词：HTTP 线程上来的，必须回到界面线程再动视图 */
        @Override public void typed(final String text){
            runOnUiThread(()->{if(foreground&&!isFinishing()&&!isDestroyed())onTypedFromPhone(text);});
        }
        public JSONObject snapshot(){
            synchronized(SOURCES_LOCK){JSONObject out=new JSONObject();
            try{
                out.put("sources",store.array("sources"));
                JSONArray subs=new JSONArray();
                for(String url:Subscriptions.urls(store)){
                    JSONObject info=Subscriptions.info(store,url);
                    subs.put(new JSONObject().put("url",url).put("count",info.optInt("count",0))
                        .put("updatedAt",info.optLong("updatedAt",0)).put("error",info.optString("error")));
                }
                out.put("subs",subs);
                // 网页要和电视上同一套配置：片单来源、订阅周期、源健康、首页栏目都带上，
                // 否则用户在手机上看到的和电视上实际生效的不是一回事
                out.put("discover",store.object("preferences").optString("discover","douban"));
                out.put("subHours",Subscriptions.refreshHours(store));
                out.put("health",store.object("source-health"));
                JSONArray cats=new JSONArray();
                for(DoubanCategories.Cat cat:DoubanCategories.list(store))cats.put(new JSONObject().put("id",cat.id).put("name",cat.name).put("type",cat.type).put("tag",cat.tag));
                out.put("cats",cats);
                out.put("maxCats",DoubanCategories.MAX);
                out.put("movieTags",new JSONArray(Arrays.asList(DoubanCategories.MOVIE_TAGS)));
                out.put("tvTags",new JSONArray(Arrays.asList(DoubanCategories.TV_TAGS)));
                out.put("version",BuildConfig.VERSION_NAME);
            }catch(Exception ignored){}
            return out;}
        }
        public String apply(JSONObject command){
            String op=command.optString("op");
            synchronized(SOURCES_LOCK){try{
                if(op.startsWith("source."))return applySource(op,command);
                if(op.equals("sub.add")){
                    String url=Catalog.httpUrl(command.optString("url"),null);
                    if(url==null)return "请填写有效的 HTTP/HTTPS 清单地址";
                    Subscriptions.add(store,url);
                    syncSubscription(url,false);    // 顺手拉一次，省得再回电视上点「立即更新」
                    return null;
                }
                if(op.equals("sub.remove")){
                    String url=command.optString("url");
                    if(url.isEmpty())return "缺少订阅地址";
                    Subscriptions.remove(store,url);
                    return null;
                }
                if(op.equals("sub.sync")){
                    String url=command.optString("url");
                    if(url.isEmpty()||!Subscriptions.urls(store).contains(url))return "订阅已不存在";
                    syncSubscription(url,false);
                    return null;
                }
                if(op.equals("sub.hours")){
                    Subscriptions.setRefreshHours(store,command.optInt("hours",6));
                    return null;
                }
                if(op.equals("pref.discover")){
                    String value=command.optString("value").equals("cms")?"cms":"douban";
                    JSONObject preferences=store.object("preferences");
                    preferences.put("discover",value);
                    store.putObject("preferences",preferences);
                    // 片单缓存是按固定 key 存的（跟来源无关），换来源必须清掉，否则首页还是上一套
                    for(String type:new String[]{"movie","tv"})for(String tag:new String[]{"热门","最新","经典","豆瓣高分","华语","欧美","动画","国产剧","美剧","韩剧","日剧","综艺","纪录片"})store.remove(Discover.key(type,tag));
                    return null;
                }
                if(op.equals("cat.reset")){
                    DoubanCategories.reset(store);
                    return null;
                }
                if(op.equals("cat.add")||op.equals("cat.update")){
                    String name=command.optString("name").trim(),tag=command.optString("tag").trim();
                    if(name.isEmpty())return "栏目名称不能为空";
                    if(tag.isEmpty())return "豆瓣标签不能为空";
                    String type=command.optString("type").equals("tv")?"tv":"movie";
                    List<DoubanCategories.Cat> cats=new ArrayList<>(DoubanCategories.list(store));
                    if(op.equals("cat.add")){
                        if(cats.size()>=DoubanCategories.MAX)return "最多 "+DoubanCategories.MAX+" 个栏目，先删一个再加";
                        cats.add(new DoubanCategories.Cat("",name,type,tag));
                    }else{
                        String id=command.optString("id");
                        boolean done=false;
                        for(int n=0;n<cats.size();n++){
                            DoubanCategories.Cat current=cats.get(n);
                            if(current.id.equals(id)){cats.set(n,new DoubanCategories.Cat(id,name,type,tag));done=true;break;}
                        }
                        if(!done)return "这个栏目已经不在列表里，请刷新页面";
                    }
                    DoubanCategories.save(store,cats);
                    return null;
                }
                if(op.equals("cat.remove")){
                    String id=command.optString("id");
                    List<DoubanCategories.Cat> cats=new ArrayList<>(DoubanCategories.list(store));
                    boolean done=false;
                    for(int n=0;n<cats.size();n++)if(cats.get(n).id.equals(id)){cats.remove(n);done=true;break;}
                    if(!done)return "这个栏目已经不在列表里，请刷新页面";
                    DoubanCategories.save(store,cats);
                    return null;
                }
                if(op.equals("cat.move")){
                    String id=command.optString("id");
                    int delta=command.optInt("delta",0);
                    List<DoubanCategories.Cat> cats=new ArrayList<>(DoubanCategories.list(store));
                    int at=-1;
                    for(int n=0;n<cats.size();n++)if(cats.get(n).id.equals(id)){at=n;break;}
                    int to=at+delta;
                    if(at<0||to<0||to>=cats.size())return "这个栏目不能再往这个方向移了";
                    Collections.swap(cats,at,to);
                    DoubanCategories.save(store,cats);
                    return null;
                }
                return "未知操作："+op;
            }catch(Exception e){
                return error(e);
            }}
        }
        public void onChanged(){
            runOnUiThread(()->{
                if(isFinishing()||isDestroyed())return;
                // 改了首页相关的东西（片单来源、栏目）要把首页也重建，不然回到首页还是旧内容
                if(page.equals("sources"))sources();
                else if(page.equals("subs"))subscriptions();
                else if(page.equals("my"))mine();
                else if(page.equals("home"))home();
            });
        }
        /**
         * 网页「下载配置文件」：把本机全部配置项原样打包成 JSON。
         *
         * 收藏、观看记录、搜索历史和 position: 续播进度都不算配置，一并跳过；
         * 其余键连类型一起带走 —— 以后新增偏好项不用再回来改这里。
         */
        public String exportJson(){
            try{return ConfigBackup.export(store).toString(2);}catch(Exception e){return "{}";}
        }
        public JSONObject previewImport(String text)throws JSONException{
            return ConfigImport.parse(text).preview();
        }
        public String importJson(String text){
            try{ConfigImport.parse(text).applyConfiguration(store);return null;}
            catch(Exception e){return error(e);}
        }
    };
    private String applySource(String op,JSONObject command)throws Exception{
        synchronized(SOURCES_LOCK){
        JSONArray array=store.array("sources");
        String key=command.optString("key");
        if(op.equals("source.add")||op.equals("source.update")){
            String url=Catalog.httpUrl(command.optString("url"),null);
            if(url==null)return "请填写有效的 HTTP/HTTPS 地址";
            String type=command.optString("type").equals("live")?"live":"vod";
            String name=command.optString("name").trim();
            if(name.isEmpty())name=type.equals("live")?"自定义直播源":"自定义源";
            int at=op.equals("source.update")?indexOfSource(array,key):-1;
            if(op.equals("source.update")&&at<0)return "这个源已经不在列表里，请刷新页面";
            JSONObject old=at>=0?array.optJSONObject(at):null;
            // 编辑时不覆盖原来的启用状态：用户停用过的源，改个名字不该被偷偷打开
            boolean enabled=old!=null?old.optBoolean("enabled",true):command.optBoolean("enabled",true);
            String newKey=Subscriptions.typeKey(type,url);
            int duplicate=indexOfSource(array,newKey);
            if(duplicate>=0&&duplicate!=at)return "这个地址已经在列表里了";
            JSONObject item=old!=null&&newKey.equals(key)?new JSONObject(old.toString()):new JSONObject();
            item.put("name",name).put("url",url).put("type",type).put("enabled",enabled).put("manual",true);
            if(old!=null&&!newKey.equals(key)){
                if(old.optBoolean("official",false))OfficialSources.dismiss(store,old.optString("type"),old.optString("url"));
                if(Subscriptions.isManaged(old))Subscriptions.dismiss(store,old.optString("type"),old.optString("url"));
            }
            if(at>=0)array.put(at,item);else array.put(item);
            store.put("sources",array);
            return null;
        }
        int at=indexOfSource(array,key);
        if(at<0)return "这个源已经不在列表里，请刷新页面";
        JSONObject source=array.optJSONObject(at);
        if(op.equals("source.toggle")){
            if(source==null)return "读取这个源失败";
            source.put("enabled",command.optBoolean("enabled",!source.optBoolean("enabled",true)));
            store.put("sources",array);
            return null;
        }
        if(op.equals("source.remove")){
            JSONArray next=new JSONArray();
            for(int n=0;n<array.length();n++){
                JSONObject s=array.optJSONObject(n);
                if(s==null||n==at)continue;
                next.put(s);
            }
            store.put("sources",next);
            if(source!=null){
                if(source.optBoolean("official",false))OfficialSources.dismiss(store,source.optString("type"),source.optString("url"));
                if(Subscriptions.isManaged(source))Subscriptions.dismiss(store,source.optString("type"),source.optString("url"));
            }
            return null;
        }
        return "未知操作："+op;
        }
    }
    private static int indexOfSource(JSONArray array,String key){
        if(key==null||key.isEmpty())return -1;
        for(int n=0;n<array.length();n++){
            JSONObject source=array.optJSONObject(n);
            if(source==null)continue;
            if(Subscriptions.sourceKey(source).equals(key))return n;
        }
        return -1;
    }
    private static String stripSlash(String url){return url==null?"":url.replaceAll("/+$","");}

    /**
     * 确保监听在跑。
     *
     * 开端口是网络操作，必须离开界面线程：主线程上 bind 会撞 Android 的
     * NetworkOnMainThread 检查，真机上表现就是「配置页永远显示启动失败」，
     * 运气差一点还会被判成 ANR。所以这里只是提交任务，结果回来后重建页面。
     */
    private void ensureConfigServer(){
        if(!foreground)return;
        final boolean configuration=page.equals("my");
        if(configuration&&!configEnabled)return;
        if(configServer!=null&&configServer.active()&&configServer.configuration()==configuration){
            configAddress=configServer.pairingAddress();configStarting=false;return;
        }
        if(configServer!=null){stopConfigServer();configEnabled=configuration;}
        if(configGaveUp)return;
        if(configStarting){
            // 启动任务万一被丢掉，configStarting 会永久为 true，页面上就永远停在「正在启动配置服务…」。
            // 超过 8 秒还没结果一律视为卡住，允许重来一次。
            if(System.currentTimeMillis()-configStartAt<8000)return;
            configStarting=false;
        }
        configStarting=true;configStartAt=System.currentTimeMillis();configAddress=null;configProblem=null;
        final int request=++configGeneration;
        try{
        // 同样不受 reset() 影响：页面重建时不能把正在 bind 端口的任务掐掉。
        configTasks.submit(()->{
            ConfigServer created=null;String address=null,problem=null;
            try{
                created=new ConfigServer(configHost,configuration);
                created.start();
                address=created.pairingAddress();
            }catch(Throwable e){
                problem="配置服务启动失败："+error(e);
                if(created!=null)try{created.stop();}catch(Throwable ignored){}
                created=null;
            }
            final ConfigServer server=created;final String addr=address;final String fail=problem;
            runOnUiThread(()->{
                if(request!=configGeneration||!foreground){
                    if(server!=null)server.stop();
                    return;
                }
                configStarting=false;
                boolean alive=!isFinishing()&&!isDestroyed();
                // 「我的」页常驻码、搜索框打字码都用这台服务，别的页面不需要
                boolean wanted=alive&&(configuration?page.equals("my")&&configEnabled:searchTip!=null&&!page.equals("my"));
                if(server==null||addr==null){
                    configGaveUp=true;
                    // 手上已经有一个在跑的服务，就别被这次失败的兜底重试抹掉
                    if(configServer!=null&&configServer.running())return;
                    configServer=null;configAddress=null;
                    if(wanted){
                        configProblem=fail==null?"配置服务启动失败":fail;
                        if(page.equals("my"))renderMineQr();else renderSearchTip();
                    }
                    return;
                }
                if(!wanted){
                    // 启动期间用户已经离开配置页：直接关掉，别在后台白占端口
                    try{server.stop();}catch(Throwable ignored){}
                    return;
                }
                if(configServer!=null&&configServer.running()){
                    // 兜底重试和原任务撞在一起时会出现第二个监听：留先起来的那个，多出来的关掉
                    try{server.stop();}catch(Throwable ignored){}
                    return;
                }
                configServer=server;configAddress=addr;configProblem=null;
                new Handler(Looper.getMainLooper()).postDelayed(()->{
                    if(configServer==server){stopConfigServer();if(foreground){if(page.equals("my"))renderMineQr();else if(searchTip!=null){ensureConfigServer();renderSearchTip();}}}
                },10L*60*1000);
                // 二维码在「我的」页顶部那一块里，只重画那一格，整页不重建（别把焦点冲掉）；
                // 搜索框那张是浮层，同样只重画卡片
                if(page.equals("my"))renderMineQr();else renderSearchTip();
            });
        });
        }catch(RejectedExecutionException e){
            // 页面已经销毁：线程池关了，界面也不在了，安静收场
            configStarting=false;
        }
    }
    private void stopConfigServer(){
        configGeneration++;configEnabled=false;
        ConfigServer running=configServer;
        configServer=null;configAddress=null;configProblem=null;configStarting=false;configGaveUp=false;
        if(running!=null)try{running.stop();}catch(Throwable ignored){}
    }
    /** 点二维码放大：电视挂在墙上、人站得远时用这个。 */
    private void showQrDialog(String address){
        try{
            LinearLayout body=Ui.column(this);
            int size=Ui.dp(this,Ui.tv(this)?380:260);
            Bitmap code=QrCode.bitmap(address,size);
            if(code!=null){
                ImageView image=new ImageView(this);
                image.setImageBitmap(code);
                image.setScaleType(ImageView.ScaleType.FIT_CENTER);
                image.setBackgroundColor(0xFFFFFFFF);
                int pad=Ui.dp(this,12);
                image.setPadding(pad,pad,pad,pad);
                LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(size,size);
                lp.gravity=Gravity.CENTER_HORIZONTAL;
                body.addView(image,lp);
            }
            body.addView(Ui.gap(this,10));
            TextView link=Ui.label(this,address,15,Ui.TEXT);
            link.setTextIsSelectable(true);
            body.addView(link);
            UiDialog.custom(this,"扫码打开配置页",body,null,null);
        }catch(Throwable e){
            Ui.message(this,"二维码生成失败："+error(e)+"\n可以直接输入这行地址："+address);
        }
    }

    // ================= 在线订阅 =================

    /**
     * 订阅管理页：列出用户填写的清单地址，可单独更新、删除。
     *
     * 有了这一页，改订阅只需要改远端 JSON，不用为了加一个源重新编译装包 ——
     * 这正是官方清单做不到的事（它的地址写死在代码里）。
     */
    private void subscriptions(){
        pushBack();reset("subs");
        List<String> subs=Subscriptions.urls(store);
        LinearLayout body=Ui.column(this);mainScroll=Ui.scroll(this,body);content.addView(mainScroll,new LinearLayout.LayoutParams(-1,0,1));
        body.addView(Ui.heading(this,"在线订阅 · "+subs.size()));
        body.addView(Ui.gap(this,12));
        int refreshHours=Subscriptions.refreshHours(store);
        body.addView(Ui.label(this,"填一个清单地址（LibreTV 清单 / TVBox 单仓 / 裸数组均可），"+Subscriptions.refreshNote(refreshHours)+"。订阅里删掉的源会同步移除。",13,Ui.MUTED));
        body.addView(Ui.gap(this,12));
        LinearLayout tools=Ui.row(this);tools.addView(Ui.primary(this,"添加订阅",this::addSubscription));tools.addView(Ui.soft(this,"自动更新："+Subscriptions.refreshLabel(refreshHours),this::pickSubInterval));tools.addView(Ui.soft(this,"立即全部更新",()->syncSubscriptions(true)));tools.addView(Ui.soft(this,"返回源管理",this::sources));
        HorizontalScrollView rowScroll=new HorizontalScrollView(this);rowScroll.setHorizontalScrollBarEnabled(false);rowScroll.setTag("h:subTools");rowScroll.addView(tools);body.addView(rowScroll);
        body.addView(Ui.gap(this,14));
        if(subs.isEmpty()){
            body.addView(Ui.label(this,"还没有订阅。添加后不用重新编译，改远端 JSON 就能增删片源。",15,Ui.MUTED));
        }
        for(String url:subs){
            JSONObject info=Subscriptions.info(store,url);
            LinearLayout card=Ui.panel(this);
            TextView address=Ui.label(this,url,14,Ui.TEXT);address.setMaxLines(2);address.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);card.addView(address);
            String detail;
            if(info.optLong("updatedAt",0)<=0)detail="尚未同步";
            else{
                int count=info.optInt("count",0);
                String issue=info.optString("error");
                detail="上次同步 "+ago(info.optLong("updatedAt",0))+" · "+count+" 个源"+(issue.isEmpty()?"":" · 失败："+issue);
            }
            card.addView(Ui.gap(this,6));
            card.addView(Ui.label(this,detail,12,info.optString("error").isEmpty()?Ui.MUTED:Ui.BAD));
            card.addView(Ui.gap(this,8));
            LinearLayout actions=Ui.row(this);
            actions.addView(Ui.soft(this,"立即更新",()->syncSubscription(url)));
            actions.addView(Ui.soft(this,"删除",()->UiDialog.confirm(this,"删除这个订阅？","订阅带来的源会一起移除；你自己手动加的源不受影响。","取消","删除",()->{Subscriptions.remove(store,url);subscriptions();})));
            card.addView(actions);
            body.addView(card);body.addView(Ui.gap(this,10));
        }
        status.setText(subs.isEmpty()?"支持 LibreTV 清单、TVBox 单仓和裸数组三种格式":"点击「立即全部更新」可手动拉取；停用的源不会被重新打开");
    }
    /** 选择订阅的自动刷新周期：仅手动 / 每 1、3、6、12、24 小时 */
    private void pickSubInterval(){
        final int[] hours={0,1,3,6,12,24};
        String[] labels={"仅手动更新","每 1 小时","每 3 小时","每 6 小时（默认）","每 12 小时","每 24 小时"};
        int current=Subscriptions.refreshHours(store),checked=0;
        for(int n=0;n<hours.length;n++)if(hours[n]==current)checked=n;
        UiDialog.list(this,"订阅自动更新周期",labels,checked,n->{
            Subscriptions.setRefreshHours(store,hours[n]);
            if(page.equals("subs"))subscriptions();
            Ui.toast(this,"订阅自动更新："+Subscriptions.refreshLabel(hours[n]));
        });
    }
    /** 相对时间：几秒前 / 几分钟前 / 几小时前 / 几天前。 */
    private static String ago(long time){
        long delta=Math.max(0,System.currentTimeMillis()-time);
        if(delta<60*1000)return "刚刚";
        if(delta<60*60*1000)return (delta/(60*1000))+" 分钟前";
        if(delta<24*60*60*1000L)return (delta/(60*60*1000))+" 小时前";
        return (delta/(24*60*60*1000L))+" 天前";
    }
    private void addSubscription(){
        LinearLayout fields=Ui.column(this);int p=Ui.dp(this,18);fields.setPadding(p,p,p,p);
        EditText url=Ui.input(this,"https://…（JSON 清单地址）");url.setInputType(android.text.InputType.TYPE_CLASS_TEXT|android.text.InputType.TYPE_TEXT_VARIATION_URI);
        fields.addView(Ui.label(this,"清单地址",13,Ui.MUTED));fields.addView(Ui.gap(this,8));fields.addView(url);
        fields.addView(Ui.gap(this,10));
        fields.addView(Ui.label(this,"支持 {sources,liveSources} 的 LibreTV 清单、含 sites 的 TVBox 单仓，以及裸数组。",12,Ui.MUTED));
        UiDialog.form(this,"添加订阅",fields,"取消","保存",()->{
            String address=Catalog.httpUrl(url.getText().toString(),null);
            if(address==null){url.setError("请输入有效的 HTTP/HTTPS 地址");return false;}
            Subscriptions.add(store,address);subscriptions();
            syncSubscription(address);
            return true;
        });
    }
    /**
     * 同步全部订阅。
     *
     * manual=false 是启动时的静默同步：失败不弹框，只在订阅列表里留下失败原因。
     */
    private void syncSubscriptions(boolean manual){
        List<String> subs=Subscriptions.urls(store);
        if(subs.isEmpty()){if(manual)Ui.toast(this,"还没有添加订阅");return;}
        if(!manual&&(autoSyncInProgress||!Subscriptions.due(store,System.currentTimeMillis())))return;
        if(!manual)autoSyncInProgress=true;
        if(manual)Ui.toast(this,"正在更新 "+subs.size()+" 个订阅…");
        try{
        // 走 syncTasks 而不是 workers：workers 的任务都记在 tasks 上，reset() 会 cancel(true)。
        // 局域网配置页点「立即更新」后紧接着就会重建页面，任务会被自己人打断。
        syncTasks.submit(()->{
            int ok=0,failed=0;String last="";
            for(String url:subs){
                try{ok+=applySubscription(url);}
                catch(Exception e){failed++;last=error(e);}
            }
            Subscriptions.markSynced(store,System.currentTimeMillis());
            final int good=ok,bad=failed;final String issue=last;
            runOnUiThread(()->{
                if(!manual)autoSyncInProgress=false;
                if(isFinishing()||isDestroyed())return;
                if(manual){
                    if(bad==0)Ui.toast(this,"订阅已更新，共 "+good+" 个源");
                    else Ui.message(this,"有 "+bad+" 个订阅更新失败："+(issue.isEmpty()?"未知原因":issue)+"\n其他订阅已正常更新。");
                }
                if(page.equals("subs"))subscriptions();else if(page.equals("sources"))sources();
            });
        });
        }catch(RejectedExecutionException e){
            if(!manual)autoSyncInProgress=false;
            if(manual)Ui.message(this,"订阅更新失败：页面已关闭");
        }
    }
    private void syncSubscription(String url){syncSubscription(url,true);}
    /**
     * 拉取一个订阅并合并。
     *
     * announce=false 是给局域网配置服务用的：那条路径跑在 HTTP 请求线程上，
     * 既不能直接弹 toast（没有 Looper 会抛异常），也不该在电视上弹出
     * 「订阅已更新」—— 用户的手正在手机上，电视那边只该安静地把列表刷新掉。
     */
    private void syncSubscription(String url,boolean announce){
        if(announce)Ui.toast(this,"正在更新订阅…");
        try{
            // 同上：这一条必须跑在不受页面重建影响的线程上。
            // 网页端点「立即更新」时，请求线程提交完任务就回 onChanged → reset()，
            // 只要任务还在 workers 里就会被 cancel(true)：Android 在 socket 读上抛
            // InterruptedIOException("thread interrupted")，界面上就成了「失败：thread interrupted」。
            syncTasks.submit(()->{
                int count=0;String issue=null;
                try{count=applySubscription(url);}catch(Throwable e){issue=error(e);}
                final int total=count;final String failure=issue;
                runOnUiThread(()->{
                    if(isFinishing()||isDestroyed())return;
                    if(page.equals("subs"))subscriptions();else if(page.equals("sources"))sources();
                    if(announce)Ui.message(this,failure==null?"订阅已更新："+total+" 个源":"订阅更新失败："+failure);
                });
            });
        }catch(RejectedExecutionException e){
            // 页面已经销毁、线程池已关闭：什么都不做，反正界面也不在了
            if(announce&&!isFinishing())Ui.message(this,"订阅更新失败："+error(e));
        }
    }
    /** 拉取并合并一个订阅，返回它当前带来的源数量。异常交给调用方转成提示。 */
    private int applySubscription(String url)throws Exception{
        final String id=Subscriptions.activeId(store,url);
        if(id.isEmpty())return 0;
        List<JSONObject> incoming;
        try{incoming=Subscriptions.parse(Net.get(url));}
        catch(Exception e){
            synchronized(SOURCES_LOCK){
                if(id.equals(Subscriptions.activeId(store,url)))Subscriptions.record(store,url,System.currentTimeMillis(),0,error(e));
            }
            throw e;
        }
        synchronized(SOURCES_LOCK){
            if(!id.equals(Subscriptions.activeId(store,url)))return 0;
            JSONArray local=store.array("sources");
            Subscriptions.merge(local,incoming,Subscriptions.readDismissed(store),url);
            store.put("sources",local);
            int mine=0;
            for(int n=0;n<local.length();n++){JSONObject source=local.optJSONObject(n);if(source!=null&&Subscriptions.ownedBy(source,url))mine++;}
            Subscriptions.record(store,url,System.currentTimeMillis(),mine,null);
            return mine;
        }
    }
    private void sources(){
        pushBack();reset("sources");
        JSONArray array=store.array("sources");JSONObject health=store.object("source-health");
        // 这一页以前是 ListView + item 里放按钮，遥控器怎么按都命中不了那三个按钮：
        // ListView 的 itemsCanFocus 默认 false，item 里的 Button 一律拿不到焦点，
        // 上下键只能滚行、按 OK 也没有入口。换成普通 ScrollView 之后走系统的焦点搜索，
        // 上下换卡片、左右进按钮、OK 执行；方向由 sourceFocus 明确指定，
        // 不再依赖不同 TV 固件的几何搜索。滚动和焦点由快照负责还原。
        LinearLayout body=Ui.column(this);mainScroll=Ui.scroll(this,body);
        content.addView(mainScroll,new LinearLayout.LayoutParams(-1,0,1));
        body.addView(Ui.heading(this,"我的片源 · "+array.length()));
        body.addView(Ui.gap(this,10));
        LinearLayout tools=Ui.row(this);
        tools.addView(Ui.primary(this,"全部测活",()->ProbeActivity.launch(this,"sources")));
        tools.addView(Ui.soft(this,"添加源",()->editSource(null)));
        tools.addView(Ui.soft(this,"订阅",this::subscriptions));
        tools.addView(Ui.soft(this,"官方清单",()->syncOfficialSources(true)));
        tools.addView(Ui.soft(this,"导入导出",this::transfer));
        HorizontalScrollView toolsScroll=new HorizontalScrollView(this);
        toolsScroll.setHorizontalScrollBarEnabled(false);toolsScroll.setTag("h:sourceTools");toolsScroll.addView(tools);
        body.addView(toolsScroll);
        sourceFocus.addTools(tools);
        body.addView(Ui.gap(this,12));
        if(array.length()==0)body.addView(Ui.label(this,"还没有片源。点上面的「添加源」手动加一个，或「订阅」填清单地址。",14,Ui.MUTED));
        for(int at=0;at<array.length();at++){
            View card=sourceCard(array,health,at);
            if(card==null)continue;
            LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(-1,-2);
            lp.bottomMargin=Ui.dp(this,8);
            body.addView(card,lp);
        }
        status.setText("停用的源不会参与搜索、推荐或直播列表");
    }

    /**
     * 一张源卡片。
     *
     * 整卡本身是焦点体（上下键落在卡片上，底色转青绿，一眼能看出选中的是哪一条），
     * 卡里的「已启用 / 编辑 / 更多」各自可聚焦（右键进去，OK 执行），
     * 卡片本身按 OK 等价于点「更多」—— 遥控器上少按几下。
     */
    private View sourceCard(final JSONArray array,final JSONObject health,final int at){
        final JSONObject source=array.optJSONObject(at);
        if(source==null)return null;   // 浏览器端刚把数组改短时 ListView/循环仍可能按旧位置要一行，这里必须挡住
        JSONObject result=Probe.sourceHealth(health,source);
        final String name=source.optString("name");
        final boolean on=source.optBoolean("enabled",true);
        final String sourceKey=Subscriptions.sourceKey(source);
        LinearLayout card=Ui.panel(this);
        Ui.focusable(card,this);
        card.setBackground(Ui.sourceCardFocus(this));
        card.setDescendantFocusability(ViewGroup.FOCUS_BEFORE_DESCENDANTS);
        card.setContentDescription("源 "+name);
        card.setOnClickListener(v->sourceOptions(sourceKey));
        LinearLayout line=Ui.row(this);
        line.addView(Ui.label(this,name,17,Ui.TEXT),new LinearLayout.LayoutParams(0,-2,1));
        Button enabled=Ui.soft(this,on?"已启用":"已停用",()->{});
        // Some TV firmware applies a platform button tint even to custom drawables.
        // Remove it here so the focused deep-green/white state stays visible.
        enabled.setBackgroundTintList(null);
        enabled.setContentDescription("启用开关 "+name+" · "+enabled.getText());
        enabled.setOnClickListener(view->{
            try{
                String failure=applySource("source.toggle",new JSONObject().put("key",sourceKey));
                if(failure!=null){Ui.message(this,failure);return;}
                JSONArray latest=store.array("sources");
                JSONObject updated=latest.optJSONObject(indexOfSource(latest,sourceKey));
                if(updated==null){sources();return;}
                // No list reconstruction: the clicked button remains the same
                // focus target even when several sources have identical names.
                enabled.setText(updated.optBoolean("enabled",true)?"已启用":"已停用");
                enabled.setContentDescription("启用开关 "+name+" · "+enabled.getText());
            }catch(Exception e){Ui.message(this,error(e));}
        });
        line.addView(enabled);
        card.addView(line);
        String state=Probe.sourceHealthText(result);
        card.addView(Ui.label(this,(source.optString("type").equals("live")?"直播 M3U":"点播 CMS")+"  ·  "+state,13,result==null||!result.has("endpoint")?Ui.MUTED:result.optBoolean("ok")?Ui.ACCENT:Ui.BAD));
        card.addView(Ui.gap(this,8));
        TextView address=Ui.label(this,source.optString("url"),11,Ui.MUTED);
        address.setMaxLines(1);address.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        card.addView(address);
        LinearLayout actions=Ui.row(this);
        Button edit=Ui.soft(this,"编辑",()->editSource(sourceKey));
        edit.setBackgroundTintList(null);
        edit.setContentDescription("编辑 "+name);
        Button more=Ui.soft(this,"更多",()->sourceOptions(sourceKey));
        more.setBackgroundTintList(null);
        more.setContentDescription("更多操作 "+name);
        actions.addView(edit);actions.addView(more);
        card.addView(actions);
        sourceFocus.addRow(sourceKey,card,enabled,edit,more);
        return card;
    }
    private void sourceOptions(String key){
        JSONArray current=store.array("sources");int at=indexOfSource(current,key);
        JSONObject source=current.optJSONObject(at);if(source==null){sources();return;}
        UiDialog.list(this,source.optString("name"),new String[]{"测试可用性","编辑","删除"},-1,n->{
            if(n==0)testSource(source);else if(n==1)editSource(key);
            else UiDialog.confirm(this,"删除这个源？","删除后该源不再参与搜索与直播，可以随时重新添加。","取消","删除",()->{
                try{String failure=applySource("source.remove",new JSONObject().put("key",key));if(failure!=null)Ui.message(this,failure);sources();}
                catch(Exception e){Ui.message(this,error(e));}
            });
        });
    }
    private void editSource(String key){
        JSONArray array=store.array("sources");int at=key==null?-1:indexOfSource(array,key);
        JSONObject old=at>=0?array.optJSONObject(at):null;
        if(key!=null&&old==null){Ui.message(this,"该源已不存在");sources();return;}
        LinearLayout fields=Ui.column(this);int p=Ui.dp(this,18);fields.setPadding(p,p,p,p);EditText name=Ui.input(this,"源名称"),url=Ui.input(this,"https://…（M3U 列表或 CMS API）");url.setInputType(android.text.InputType.TYPE_CLASS_TEXT|android.text.InputType.TYPE_TEXT_VARIATION_URI);
        // 类型选择也用胶囊，不用系统 Spinner
        final int[] typeIndex={0};final LinearLayout typeRow=Ui.row(this);
        Button live=Ui.chipOutline(this,"直播 M3U / M3U8",true,()->{typeIndex[0]=0;markChip(typeRow,0);});
        Button vod=Ui.chipOutline(this,"点播 Apple CMS JSON",false,()->{typeIndex[0]=1;markChip(typeRow,1);});
        typeRow.addView(live);typeRow.addView(vod);
        fields.addView(Ui.label(this,"类型",13,Ui.MUTED));fields.addView(Ui.gap(this,8));fields.addView(typeRow);fields.addView(Ui.gap(this,12));fields.addView(name);fields.addView(Ui.gap(this,10));fields.addView(url);
        if(old!=null){name.setText(old.optString("name"));url.setText(old.optString("url"));if(old.optString("type").equals("vod")){typeIndex[0]=1;markChip(typeRow,1);}}
        UiDialog.form(this,key==null?"添加源":"编辑源",fields,"取消","保存",()->{
            try{
                JSONObject command=new JSONObject().put("name",name.getText().toString()).put("url",url.getText().toString())
                    .put("type",typeIndex[0]==0?"live":"vod");
                if(key!=null)command.put("key",key);
                String failure=applySource(key==null?"source.add":"source.update",command);
                if(failure!=null){Ui.message(this,failure);return false;}
                sources();return true;
            }catch(Exception e){Ui.message(this,error(e));return false;}
        });
    }
    private void testSource(JSONObject source){Ui.toast(this,"正在检测…");int token=generation;tasks.add(workers.submit(()->{Probe.Session session=new Probe.Session();Catalog.Item item=new Catalog.Item();item.title=source.optString("name");item.source=source.optString("url");item.live=source.optString("type").equals("live");item.url=item.live?item.source:cmsUrl(item.source,"videolist",null,null);Probe.Result result=session.check(item,true);session.cancel();runOnUiThread(()->{JSONObject health=store.object("source-health");try{health.put(Probe.sourceHealthKey(result.kind,item.source),result.json());store.putObject("source-health",health);}catch(Exception ignored){}if(!current(token))return;if(page.equals("sources"))sources();Ui.message(this,Probe.sourceHealthText(result.json())+"\n仅检查一个样本流是否可达，不能保证所有线路或设备解码正常。");});}));}
    private void transfer(){UiDialog.list(this,"源配置迁移",new String[]{"导入 JSON 文件","导出完整备份","导出为 TVBox 订阅"},-1,n->{
        boolean opened=n==0?DocumentPicker.openImport(this::startActivityForResult,21):
            DocumentPicker.openExport(this::startActivityForResult,n==1?22:23,n==1?"LibreTV-App-settings.json":"LibreTV-TVBox.json");
        if(!opened){
            // 旧电视可能只有 GET_CONTENT，也可能完全没有文件选择器。只打开「我的」页，
            // 不自动开启配置服务；仍由用户在可信 Wi-Fi 上显式开启临时配对。
            String note=n==0?"电视没有可用的文件选择器。可以在手机上导入旧版 JSON 片源清单或新版配置备份，收藏、观看记录与续播不会被覆盖。":
                "电视没有可用的文件保存器。手机网页可以导出片源、订阅、栏目与偏好配置（不含收藏和观看记录；完整备份和 TVBox 导出仍需文件保存器）。";
            UiDialog.confirm(this,"无法打开文件选择",note+"\n\n请回到「我的」，点「开启手机配置」，在同一可信 Wi-Fi 下扫码后进入「配置导入 / 导出」。","取消","前往我的",this::mine);
        }
    });}
    @Override protected void onActivityResult(int request,int result,Intent data){super.onActivityResult(request,result,data);if(result!=RESULT_OK||data==null||data.getData()==null)return;try{
        if(request==22){JSONObject json=ConfigBackup.export(store).put("backup","full").put("favorites",store.array("favorites")).put("history",store.array("history")).put("positions",store.exportPositions());try(OutputStream out=getContentResolver().openOutputStream(data.getData())){out.write(json.toString(2).getBytes("UTF-8"));}Ui.toast(this,"已导出配置");}
        else if(request==23){
            // 导出为 TVBox 订阅：只带当前启用的源；没有可导出的源时不要留下一个空文件
            JSONObject tvbox=TvboxExport.build(store.array("sources"));
            int sites=tvbox.optJSONArray("sites").length(),lives=tvbox.optJSONArray("lives").length();
            if(sites+lives==0)throw new IOException("没有已启用的点播或直播源可导出");
            try(OutputStream out=getContentResolver().openOutputStream(data.getData())){out.write(tvbox.toString(2).getBytes("UTF-8"));}
            Ui.toast(this,"已导出 TVBox 订阅："+sites+" 个点播站点、" +lives+" 个直播源");
        }
        else if(request==21){
            ConfigImport.Plan plan;
            try(InputStream in=getContentResolver().openInputStream(data.getData())){
                plan=ConfigImport.parse(ConfigImport.read(in));
            }
            JSONObject j=plan.root;
            String summary=plan.summary();
            if(plan.versioned()){
                ConfigBackup.Validated config=plan.config;
                boolean full="full".equals(j.optString("backup"))&&(j.optJSONArray("favorites")!=null||j.optJSONArray("history")!=null);
                Runnable sourceOnly=()->{plan.applyConfiguration(store);sources();};
                if(full){
                    UiDialog.list(this,"选择恢复范围",new String[]{"仅恢复配置（保留收藏与记录）","完整恢复（覆盖收藏、记录及续播）"},0,n->{
                        if(n==0)UiDialog.confirm(this,"恢复配置？","包含 "+summary+"。将替换片源、订阅与偏好，保留本机收藏、记录及续播。","取消","恢复",sourceOnly);
                        else UiDialog.confirm(this,"完整恢复备份？","本机收藏、观看记录及续播进度将被备份中的数据替换。","取消","覆盖恢复",()->{config.apply(store);store.restoreViewingData(j.optJSONArray("favorites"),j.optJSONArray("history"),j.optJSONObject("positions"));sources();});
                    });
                }else UiDialog.confirm(this,"恢复配置？","包含 "+summary+"。将替换片源、订阅与偏好，保留本机收藏、记录及续播。","取消","恢复",sourceOnly);
                return;
            }
            JSONArray imported=plan.sources;
            Runnable sourceOnly=()->{plan.applyConfiguration(store);sources();};
            if(j.optInt("version")==1&&(j.optJSONArray("favorites")!=null||j.optJSONArray("history")!=null)){
                UiDialog.list(this,"选择旧版备份恢复范围",new String[]{"仅导入片源（保留收藏与记录）","完整恢复（覆盖收藏、记录及续播）"},0,n->{
                    if(n==0)UiDialog.confirm(this,"导入 "+imported.length()+" 个源？","包含 "+summary+"。将替换片源，本机收藏、记录及续播不受影响。","取消","导入",sourceOnly);
                    else UiDialog.confirm(this,"完整恢复旧版备份？","本机收藏、观看记录及续播进度将被备份中的数据替换。","取消","覆盖恢复",()->{
                        synchronized(SOURCES_LOCK){store.put("sources",imported);if(j.optJSONObject("preferences")!=null)store.putObject("preferences",j.optJSONObject("preferences"));}
                        store.restoreViewingData(j.optJSONArray("favorites"),j.optJSONArray("history"),j.optJSONObject("positions"));sources();
                    });
                });
            }else UiDialog.confirm(this,"导入 "+imported.length()+" 个源？","包含 "+summary+"。将替换片源，本机收藏、记录及续播不受影响。","取消","导入",sourceOnly);
        }
    }catch(Exception e){Ui.message(this,"操作失败："+error(e));}}
    private void about(){LinearLayout body=Ui.column(this);body.addView(Ui.label(this,"静观 TV · 非官方 LibreTV 客户端\n手机触屏 / Android TV 遥控器通用\n最低 Android 5.0，Android 8.0 及以上自动使用系统证书库\n\n支持 HTTP/HTTPS M3U、Apple CMS JSON 和原生 HLS/MP4 播放。量子、非凡、光速等网页分享线路会在播放前自动解析成 m3u8 直链；不支持 Spider 引擎。\n\n在线订阅：可在「源管理 → 订阅」里填写清单地址，启动时与按设定周期（默认每 6 小时，也可设为仅手动）自动同步，改源无需重装。\n\n首页推荐栏目：在「我的 → 首页推荐栏目」里可自定义栏目名称、类型（电影/剧集）与豆瓣标签，最多 20 栏。\n\nTVBox 导出：在「源管理 → 导入导出 → 导出为 TVBox 订阅」可把已启用的源导出成 TVBox 可用的 JSON 订阅。\n\n上游：LibreSpark/LibreTV\n许可：AGPL-3.0-or-later\n原生 Android 端：2026-10-25\n本软件按原样提供，不作担保。源码和许可可在仓库查看。",14,Ui.MUTED));
        UiDialog.custom(this,getString(R.string.app_name)+" "+BuildConfig.VERSION_NAME,body,"源码与许可",()->{try{startActivity(new Intent(Intent.ACTION_VIEW,Uri.parse("https://github.com/wangshaojie/LibreTV-App")));}catch(ActivityNotFoundException e){Ui.message(this,"此设备未安装浏览器，请用手机或电脑访问：\nhttps://github.com/wangshaojie/LibreTV-App");}});}
    private String error(Throwable e){if(e==null)return "未知原因";return e.getMessage()==null||e.getMessage().isEmpty()?e.getClass().getSimpleName():e.getMessage();}
    /**
     * 触控检测：MainActivity 窗口里任何一次手指触摸都会先经过这里。
     *
     * 记下来「这台设备摸得到屏幕」，详情页据此不再给搜索框挂扫码提示 ——
     * 能直接点屏幕打字，何必再掏手机。
     */
    @Override public boolean dispatchTouchEvent(MotionEvent ev){
        // 记下来「这台设备摸得到屏幕」：检测到触控后收起搜索框扫码卡片
        if(LibreTvApplication.noteTouch(this,ev)&&searchTip!=null)syncSearchTip();
        return super.dispatchTouchEvent(ev);
    }
    @Override protected void onResume(){super.onResume();foreground=true;if(store==null)return;subscriptionTimer.removeCallbacks(subscriptionTick);subscriptionTimer.post(subscriptionTick);channelHealth=store.object("channel-health");
        // 这些页面会因为数据变化（收藏、源状态）需要重建；重建后由快照把滚动位置和焦点还原回去
        if(page.equals("favorites")||page.equals("history"))saved(page);else if(page.equals("sources"))sources();else if(page.equals("subs"))subscriptions();else if(page.equals("my"))mine();else if(page.equals("live"))filter();refreshSourceGraph();}
    private void restorePage(Bundle saved){
        if(saved==null){home();return;}
        String next=saved.getString("page","home");String term=saved.getString("query","");
        if(next.equals("vod")){
            catalogType=saved.getString("catalogType","movie");catalogTag=saved.getString("catalogTag","热门");
            Snapshot s=snapshots.get("vod");if(s!=null)s.term="";
            vod();
            if(query!=null)query.setText(term);
            if(!term.isEmpty())searchVod();
        }else if(next.equals("live")){restoreLiveIndex=saved.getInt("liveSource",0);restoreGroup=saved.getString("group","");live();if(query!=null)query.setText(term);}
        else if(next.equals("sources"))sources();else if(next.equals("subs"))subscriptions();else if(next.equals("my"))mine();else if(next.equals("history")||next.equals("favorites"))saved(next);
        else if(next.startsWith("catalog"))browse(saved.getString("catalogType","movie"),saved.getString("catalogTag","热门"));else home();
    }
    @Override protected void onSaveInstanceState(Bundle out){out.putString("page",page);out.putString("query",query==null?"":query.getText().toString());out.putString("group",group);out.putInt("liveSource",liveSourceIndex);out.putString("catalogType",catalogType);out.putString("catalogTag",catalogTag);super.onSaveInstanceState(out);}
    /**
     * 返回键：一级页面退出应用，其余情况按返回栈回上一级。
     *
     * 退出弹框的焦点默认落在「继续浏览」而不是「退出」——
     * 遥控器按一次 OK 就退出应用是最危险的一种默认，破坏性操作必须由用户主动选。
     */
    @Override public void onBackPressed(){
        if(!backStack.isEmpty()){String target=backStack.pop();goTo(target);return;}
        if(!page.equals("home")){goTo("home");return;}
        UiDialog.confirm(this,"退出 静观 TV？","退出后将停止记录播放进度，正在播放的内容会中断。","继续浏览","退出应用",this::finish,true);
    }
    @Override protected void onPause(){foreground=false;subscriptionTimer.removeCallbacks(subscriptionTick);hideSearchQr();stopConfigServer();super.onPause();}
    @Override protected void onDestroy(){
        graphHandler.removeCallbacks(sourceGraphRefresh);if(store!=null)store.unwatch(graphListener);
        stopConfigServer();
        generation++;
        // workers 是界面任务，离开就断；syncTasks 上可能还有一次已经在跑的网络请求，
        // 用 shutdown 让它自然收尾（shutdownNow 会在 socket 读上把它掐掉，订阅记录又被写成失败）。
        workers.shutdownNow();
        syncTasks.shutdown();
        configTasks.shutdown();
        super.onDestroy();
    }

    /**
     * 电视端把初始焦点放在左侧导航，而不是搜索框。
     *
     * 必须等窗口真正拿到焦点才能 requestFocus —— onCreate / onResume 阶段窗口还没 focus，
     * 请求会被系统忽略，结果焦点落到搜索框上，软键盘随即弹出，
     * 电视屏幕下半被键盘面板盖住，用户第一眼看到的是一片灰。
     *
     * 从详情页返回时也会走到这里，但位置恢复（restoreSnapshot）在下一帧执行，
     * 会把焦点重新放回原来那张卡片 —— 返回后仍然停在离开前的那一屏。
     */
    @Override public void onWindowFocusChanged(boolean hasFocus){
        super.onWindowFocusChanged(hasFocus);
        if(!hasFocus||!(Ui.tv(this)||Ui.tablet(this)))return;
        if(!focusInitialized){
            focusInitialized=true;
            // 初始焦点要落在左侧导航，而不是搜索框。
            //
            // 系统按几何位置挑初始焦点：搜索框在顶栏（y 更小），导航项在侧栏（y 更大），
            // 所以搜索框总是先被选中。遥控器用户开机看到的却是「焦点在搜索框」，
            // 按 DOWN 没反应（单行输入框不换行），再按才莫名其妙跳到侧栏 —— 非常别扭。
            //
            // 这里延后几拍把焦点夺回导航栏；EditText 在布局过程中还会再次 requestFocus，
            // 所以要分几次试。
            //
            // 两个收口，都是为了不再「动不动跳首页」：
            // 落位成功一次就收工（homeFocusSettled），后面几次补抢直接作废；
            // 当前焦点为 null 时这一拍什么都不做（以前会无条件 requestFocus("home")，
            // 而页面重建的瞬间焦点恰好就是 null，于是用户刚点进「源管理」就被拽回首页）。
            final View decor=getWindow().getDecorView();
            for(int i=0;i<4;i++)decor.postDelayed(()->{
                if(homeFocusSettled)return;
                Button home=navigation.get("home");
                if(home==null)return;
                View current=getCurrentFocus();
                if(current==null)return;
                if(current==query){home.requestFocus();((android.view.inputmethod.InputMethodManager)getSystemService(INPUT_METHOD_SERVICE)).hideSoftInputFromWindow(decor.getWindowToken(),0);}
                homeFocusSettled=true;
            },220+i*260);
            return;
        }
        // 之后每次窗口重新拿到焦点（从播放器、系统对话框回来），整窗没焦点就就近恢复
        if(getWindow().getDecorView().findFocus()==null)getWindow().getDecorView().post(this::restoreFocusAfterFocusLoss);
    }
}
