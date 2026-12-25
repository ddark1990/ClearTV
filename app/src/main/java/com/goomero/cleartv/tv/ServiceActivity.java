package com.goomero.cleartv.tv;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.text.TextUtils;
import android.util.Log;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import com.goomero.cleartv.Panel;
import com.goomero.cleartv.Ui;
import com.goomero.cleartv.state.BrowseLoad;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The native ClearTV screen for a video service (YouTube, Tubi, Prime Video): ClearTV's graphite layout and
 * D-pad focus with the service's logo and accent. A section rail on the left (search, the service's sections,
 * account), the focused title's details on top, and rows of artwork drawn by {@link ShelfView}. OK plays or opens,
 * BACK steps back through opened pages, MENU has reload and sign-in/out.
 */
public final class ServiceActivity extends Activity implements ShelfView.Listener {
    private static final String TAG = "CTV.Service";
    public static final String EXTRA_SERVICE = "service", EXTRA_URL = "url", EXTRA_SIGNIN = "signin", EXTRA_ITEM = "item";
    /** With {@link #EXTRA_ITEM}: open that title's "More like this" grid instead of the title (the player's option). */
    public static final String EXTRA_SIMILAR = "similar";
    /** Open straight into the profile picker (Settings → "switch profile"). */
    public static final String EXTRA_PROFILES = "ctvProfiles";

    private static final class PageState {
        final String title;
        final Item.Page page;
        int row, col;

        PageState(String title, Item.Page page) {
            this.title = title;
            this.page = page;
        }
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private android.widget.ScrollView followedScroll;
    private LinearLayout followedList;
    private View railSpacer;
    private int followedGen;
    private boolean twitchLayout;
    private Source source;
    private Images images, heroImages;
    private FrameLayout heroBox, previewBox;
    private HoverPreview preview;
    private ImageView hero;
    private LinearLayout actionsRow, seasonRow;
    private android.widget.HorizontalScrollView seasonScroll;
    private Item.Detail detail;
    private final List<TextView> actionButtons = new ArrayList<>();
    private FrameLayout root;
    private LinearLayout rail;
    private TextView accountItem, searchItem;
    private final List<TextView> navItems = new ArrayList<>();
    private TextView crumb, title, meta, desc, status;
    private EditText searchBox;
    private ShelfView shelf;
    private Panel panel;
    private View codeCard;
    private ProfileCard profileCard;
    /** Services whose picker already opened in this run of the app ("ask every time", first time after sign-in). */
    private static final java.util.Set<String> profileAsked = new java.util.HashSet<>();
    private int accent;
    private int selectedNav = -1;
    private String navTitle = "";
    private Item.Page current;

    /** The hidden-channels list ({@link HiddenChannels}) as this screen last applied it. */
    private String hiddenStamp = "[]";
    /** Sources that name the channel of another service's tile (all-services search), by service id. */
    private final java.util.Map<String, Source> keySources = new java.util.HashMap<>();
    /** The Continue watching row put on top of the first section, or null when there is none. */
    private volatile Item.Shelf continueRow;
    private final ArrayList<PageState> stack = new ArrayList<>();
    private final BrowseLoad browse = new BrowseLoad();

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        String id = getIntent().getStringExtra(EXTRA_SERVICE);
        source = Source.create(this, id == null ? "youtube" : id);
        accent = Ui.serviceAccent(source.accent());
        buildUi();
        images = new Images(this, shelf.cardWidthPx(), new Runnable() {
            @Override
            public void run() {
                shelf.invalidate();
            }
        });
        shelf.setImages(images);
        heroImages = new Images(this, Ui.dp(this, 640), new Runnable() {
            @Override
            public void run() {
                refreshHero();
            }
        });
        hiddenStamp = HiddenChannels.stamp(this);
        selectNav(0);
        if (source.id().equals("all")) openSearch();
        handleIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIntent(intent);
    }

    public static final String EXTRA_VOICE = "ctvVoice";

    private void handleIntent(Intent in) {
        if (in.getBooleanExtra(EXTRA_VOICE, false)) {
            in.removeExtra(EXTRA_VOICE);
            main.post(new Runnable() {
                @Override
                public void run() {
                    voiceSearch();
                }
            });
        }
        boolean direct = in.getBooleanExtra(EXTRA_SIGNIN, false) || in.getStringExtra(EXTRA_ITEM) != null
                || in.getStringExtra(EXTRA_URL) != null;
        if (in.getBooleanExtra(EXTRA_PROFILES, false) && source.hasProfiles() && source.signedIn()) {
            in.removeExtra(EXTRA_PROFILES);
            profileAsked.add(source.id());
            direct = true;
            main.post(new Runnable() {
                @Override
                public void run() {
                    showProfiles(false);
                }
            });
        }
        // the profile picker: every time when asked to, else once while no profile was chosen yet
        if (!direct && source.hasProfiles() && source.signedIn() && !profileAsked.contains(source.id())
                && (source.askProfile() || source.profileId().isEmpty())) {
            profileAsked.add(source.id());
            main.post(new Runnable() {
                @Override
                public void run() {
                    showProfiles(true);
                }
            });
        }
        if (in.getBooleanExtra(EXTRA_SIGNIN, false)) {
            in.removeExtra(EXTRA_SIGNIN);
            main.post(new Runnable() {
                @Override
                public void run() {
                    account();
                }
            });
        }
        // a tile from home (Continue watching, favourites, all-services search): open it like a click here
        final Item fromHome = Library.decode(in.getStringExtra(EXTRA_ITEM));
        if (fromHome != null) {
            in.removeExtra(EXTRA_ITEM);
            final boolean similar = in.getBooleanExtra(EXTRA_SIMILAR, false);
            in.removeExtra(EXTRA_SIMILAR);
            main.post(new Runnable() {
                @Override
                public void run() {
                    if (similar) showSimilar(fromHome);
                    else onClickItem(fromHome);
                }
            });
            return;
        }
        String url = in.getStringExtra(EXTRA_URL);
        if (url != null && source.id().equals("prime")) {
            // a Prime Video title link opens its native title page
            in.removeExtra(EXTRA_URL);
            String path = Uri.parse(url).getPath();
            if (path != null && path.startsWith("/detail/")) {
                final Item it = new Item(Item.PAGE, path, "Title", "", "", "", path);
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        onClickItem(it);
                    }
                });
            }
            return;
        }
        if (url == null || !source.id().equals("youtube")) return;
        in.removeExtra(EXTRA_URL);
        Uri u = Uri.parse(url);
        String v = u.getQueryParameter("v");
        if (v == null && "youtu.be".equals(u.getHost()) && u.getPath() != null && u.getPath().length() > 1) v = u.getPath().substring(1);
        if (v == null && url.contains("#/watch?v=")) v = Uri.parse("https://x/?" + url.substring(url.indexOf("#/watch?") + 8)).getQueryParameter("v");
        if (v != null) {
            // a link carries only the id: get the title, channel and thumbnail before the player opens and saves progress
            final String id = v;
            io.execute(new Runnable() {
                @Override
                public void run() {
                    Item bare = new Item(Item.VIDEO, id, "", "", "", "", "");
                    Item full = Library.resolve("youtube", bare);
                    final Item it = full != null ? full : Library.withThumbOf(bare);
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            if (!isFinishing()) play(it);
                        }
                    });
                }
            });
        }
    }

    // ------------------------------------------------------------------------------------------- UI

    /** Layout engine (theme): "classic", "apple" (top tabs over a full-bleed backdrop) or "rail" (wide sidebar, banner). */
    private final boolean apple = Ui.ENGINE.equals("apple"), sidebar = Ui.ENGINE.equals("rail");
    private String focusArt;

    private void buildUi() {
        Context c = this;
        root = new FrameLayout(c);
        // the background with the hint of the service's theme, a soft wash of its colour from the top left, painted
        // as one opaque gradient (the colour already mixed into the background) rather than a second full-screen layer
        int tint = Ui.serviceAccent(source.accent2());
        if ((Ui.BG >>> 24) == 0xFF) {
            root.setBackground(new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                    new int[]{mix(Ui.BG, tint, 0x38), mix(Ui.BG, tint, 0x0A), Ui.BG}));
        } else {
            root.setBackgroundColor(Ui.BG);
            View wash = new View(c);
            wash.setBackground(new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                    new int[]{(tint & 0x00FFFFFF) | 0x38000000, (tint & 0x00FFFFFF) | 0x0A000000, 0x00000000}));
            root.addView(wash, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }

        // title pages: the title's artwork top right, fading into the background on its left and bottom edges
        heroBox = new FrameLayout(c);
        hero = new ImageView(c);
        hero.setScaleType(ImageView.ScaleType.CENTER_CROP);
        heroBox.addView(hero, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        View fadeL = new View(c);
        fadeL.setBackground(new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, new int[]{Ui.BG, (Ui.BG & 0x00FFFFFF) | 0x99000000, 0x00000000}));
        heroBox.addView(fadeL, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        View fadeB = new View(c);
        // apple: a long, eased fade so the full-bleed backdrop melts into the background with no visible edge
        fadeB.setBackground(new GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP, apple
                ? new int[]{Ui.BG, (Ui.BG & 0x00FFFFFF) | 0xCC000000, (Ui.BG & 0x00FFFFFF) | 0x40000000, 0x00000000}
                : new int[]{Ui.BG, 0x00000000}));
        heroBox.addView(fadeB, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(c, apple ? 300 : 120), Gravity.BOTTOM));
        heroBox.setVisibility(View.GONE);
        root.addView(heroBox, heroParams());
        // hover previews: the same corner box, its own fades, shown only while a preview plays
        previewBox = new FrameLayout(c);
        previewBox.addView(new View(c));
        View pfL = new View(c);
        pfL.setBackground(new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, new int[]{Ui.BG, (Ui.BG & 0x00FFFFFF) | 0x99000000, 0x00000000}));
        previewBox.addView(pfL, new FrameLayout.LayoutParams(Ui.dp(c, 260), ViewGroup.LayoutParams.MATCH_PARENT));
        View pfB = new View(c);
        pfB.setBackground(new GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP, new int[]{Ui.BG, 0x00000000}));
        previewBox.addView(pfB, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(c, apple ? 200 : 60), Gravity.BOTTOM));
        previewBox.setVisibility(View.GONE);
        root.addView(previewBox, heroParams());
        if (apple || sidebar) {
            // apple and rail: the backdrop of whatever is focused is always there
            heroBox.setVisibility(View.VISIBLE);
            if (sidebar) {
                heroBox.setBackground(Ui.rounded(Ui.DEEP, Ui.dp(c, Math.max(Ui.RADIUS, 8))));
                heroBox.setClipToOutline(true);
                previewBox.setBackground(Ui.rounded(Ui.DEEP, Ui.dp(c, Math.max(Ui.RADIUS, 8))));
                previewBox.setClipToOutline(true);
            }
        }
        preview = new HoverPreview(this, source, io, previewBox);

        LinearLayout row = new LinearLayout(c);
        row.setOrientation(apple ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
        row.setPadding(Ui.dp(c, Ui.SAFE_X - 8), Ui.dp(c, Ui.SAFE_Y), Ui.dp(c, Ui.SAFE_X - 24), Ui.dp(c, Ui.SAFE_Y - 12));
        root.addView(row, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // section rail
        rail = new LinearLayout(c);
        rail.setOrientation(apple ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
        if (apple) rail.setGravity(Gravity.CENTER_VERTICAL);
        if (sidebar) {
            // a wide frosted sidebar, full height
            rail.setBackground(Ui.rounded(Ui.CARD_FILL, Ui.dp(c, Math.max(Ui.RADIUS, 8))));
            rail.setPadding(Ui.dp(c, Ui.S1), Ui.dp(c, Ui.S2), Ui.dp(c, Ui.S1), Ui.dp(c, Ui.S2));
        }
        LinearLayout brand = new LinearLayout(c);
        brand.setOrientation(LinearLayout.HORIZONTAL);
        brand.setGravity(Gravity.CENTER_VERTICAL);
        brand.setPadding(Ui.dp(c, Ui.S1), 0, apple ? Ui.dp(c, Ui.S3) : 0, apple ? 0 : Ui.dp(c, Ui.S1));
        ImageView logo = new ImageView(c);
        Bitmap lb = null;
        try (InputStream in = getAssets().open("icons/" + source.iconKey() + ".webp")) {
            lb = BitmapFactory.decodeStream(in);
        } catch (IOException ignored) {
        }
        if (lb != null) {
            logo.setImageBitmap(lb);
            brand.addView(logo, new LinearLayout.LayoutParams(Ui.dp(c, 26), Ui.dp(c, 26)));
        }
        TextView name = Ui.kicker(c, source.name(), 13, Ui.TEXT);
        name.setPadding(Ui.dp(c, Ui.S1), 0, 0, 0);
        Ui.oneLine(name);
        brand.addView(name);
        rail.addView(brand);
        View bar = new View(c);
        bar.setBackgroundColor(accent);
        LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(Ui.dp(c, 36), Ui.dp(c, 2));
        barLp.setMargins(Ui.dp(c, Ui.S1), 0, 0, Ui.dp(c, Ui.S1));
        if (!apple) rail.addView(bar, barLp);

        searchItem = railItem("Search", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openSearch();
            }
        });
        final List<Source.Nav> navs = source.navs();
        for (int i = 0; i < navs.size(); i++) {
            final int idx = i;
            navItems.add(railItem(navs.get(i).label, new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    selectNav(idx);
                }
            }));
        }
        if ("twitch".equals(source.id())) {
            followedScroll = new android.widget.ScrollView(c);
            followedScroll.setVerticalScrollBarEnabled(false);
            followedList = new LinearLayout(c);
            followedList.setOrientation(LinearLayout.VERTICAL);
            followedScroll.addView(followedList, new android.widget.ScrollView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            followedScroll.setVisibility(View.GONE);
            rail.addView(followedScroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        }
        View spacer = new View(c);
        rail.addView(spacer, apple ? new LinearLayout.LayoutParams(0, 1, 1) : new LinearLayout.LayoutParams(1, 0, 1));
        railSpacer = spacer;
        accountItem = railItem("", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                account();
            }
        });
        updateAccountItem();
        refreshFollowedSidebar();
        if ("twitch".equals(source.id())) {
            arrangeTwitchLayout(c, row, rail, brand, bar);
        } else if (apple) row.addView(rail, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(c, 40)));
        else row.addView(rail, new LinearLayout.LayoutParams(Ui.dp(c, sidebar ? 212 : 172), ViewGroup.LayoutParams.MATCH_PARENT));

        // content
        LinearLayout content = new LinearLayout(c);
        content.setOrientation(LinearLayout.VERTICAL);
        // apple: the title sits low on the backdrop; rail: inside the banner's lower half
        content.setPadding(apple ? Ui.dp(c, Ui.S1) : Ui.dp(c, Ui.S3), Ui.dp(c, apple ? 56 : sidebar ? 92 : 0), 0, 0);
        if (sidebar) content.setPadding(Ui.dp(c, Ui.S3 + Ui.S3), Ui.dp(c, 92), 0, 0);
        if (twitchLayout) content.setPadding(Ui.dp(c, 4), Ui.dp(c, 4), 0, 0);
        String ads = com.goomero.cleartv.AdsNote.of(source.id());
        crumb = Ui.oneLine(Ui.kicker(c, ads == null ? source.name() : source.name() + " · " + ads, 11, Ui.SOFT));
        content.addView(crumb);
        title = Ui.text(c, "", 24, Ui.TEXT);
        title.setTypeface(Ui.display(c));
        Ui.oneLine(title);
        content.addView(title, Ui.below(c, Ui.S_HALF));
        meta = Ui.kicker(c, "", 11, accent);
        Ui.oneLine(meta);
        content.addView(meta, Ui.below(c, Ui.S_HALF));
        desc = Ui.text(c, "", 14, Ui.MUTED);
        Ui.lines(desc, 2);
        desc.setMinLines(2); // the header keeps its height whatever is focused, so the shelves never jump
        LinearLayout.LayoutParams dlp = Ui.below(c, Ui.S1);
        dlp.rightMargin = Ui.dp(c, Ui.S3);
        content.addView(desc, dlp);

        // title page controls: Play/Resume, trailer, watchlist; then the season selector
        actionsRow = new LinearLayout(c);
        actionsRow.setOrientation(LinearLayout.HORIZONTAL);
        actionsRow.setGravity(Gravity.CENTER_VERTICAL);
        actionsRow.setVisibility(View.GONE);
        LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(c, 40));
        alp.topMargin = Ui.dp(c, Ui.S2);
        content.addView(actionsRow, alp);
        seasonScroll = new android.widget.HorizontalScrollView(c);
        seasonScroll.setHorizontalScrollBarEnabled(false);
        seasonScroll.setClipToPadding(false);
        seasonScroll.setPadding(Ui.dp(c, Ui.S_HALF), Ui.dp(c, Ui.S_HALF), Ui.dp(c, Ui.S3), Ui.dp(c, Ui.S_HALF));
        seasonRow = new LinearLayout(c);
        seasonRow.setOrientation(LinearLayout.HORIZONTAL);
        seasonScroll.addView(seasonRow);
        seasonScroll.setVisibility(View.GONE);
        LinearLayout.LayoutParams sslp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(c, 40));
        sslp.topMargin = Ui.dp(c, Ui.S1);
        content.addView(seasonScroll, sslp);

        searchBox = new EditText(c);
        searchBox.setId(View.generateViewId());
        searchBox.setSingleLine(true);
        searchBox.setInputType(InputType.TYPE_CLASS_TEXT);
        searchBox.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        searchBox.setHint(source.searchHint());
        searchBox.setHintTextColor(Ui.SOFT);
        searchBox.setTextColor(Ui.TEXT);
        searchBox.setTextSize(16);
        searchBox.setPadding(Ui.dp(c, 14), 0, Ui.dp(c, 14), 0);
        searchBox.setBackground(focusBg(Ui.BAR));
        searchBox.setVisibility(View.GONE);
        searchBox.setOnEditorActionListener(new TextView.OnEditorActionListener() {
            @Override
            public boolean onEditorAction(TextView v, int action, KeyEvent ev) {
                runSearch();
                return true;
            }
        });
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(c, 40));
        slp.setMargins(0, Ui.dp(c, Ui.S1), Ui.dp(c, Ui.S3), 0);
        content.addView(searchBox, slp);

        FrameLayout shelfFrame = new FrameLayout(c);
        shelf = new ShelfView(c);
        shelf.setId(View.generateViewId());
        shelf.setAccent(accent);
        shelf.setListener(this);
        shelfFrame.addView(shelf, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        status = Ui.kicker(c, "", 13, Ui.MUTED);
        status.setGravity(Gravity.CENTER);
        status.setPadding(Ui.dp(c, Ui.S4), 0, Ui.dp(c, Ui.S4), 0);
        status.setLineSpacing(0, Ui.LINE_H);
        shelfFrame.addView(status, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));
        LinearLayout.LayoutParams flp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1);
        flp.topMargin = Ui.dp(c, Ui.S2);
        content.addView(shelfFrame, flp);
        if (apple) row.addView(content, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        else row.addView(content, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1));
        if (apple || sidebar) textRightMargin(Ui.S3);

        panel = new Panel(c, root);
        setContentView(root);
        // the opaque root covers the whole window: the window's own background fill under it is wasted drawing
        if ((Ui.BG >>> 24) == 0xFF) getWindow().setBackgroundDrawable(null);
        updateAccountItem();
    }

    /** {@code over} at alpha {@code a} (0-255) on the opaque {@code base}. */
    private static int mix(int base, int over, int a) {
        int r = (((base >> 16) & 0xFF) * (255 - a) + ((over >> 16) & 0xFF) * a) / 255;
        int g = (((base >> 8) & 0xFF) * (255 - a) + ((over >> 8) & 0xFF) * a) / 255;
        int b = ((base & 0xFF) * (255 - a) + (over & 0xFF) * a) / 255;
        return 0xFF000000 | (r << 16) | (g << 8) | b;
    }

    private Drawable focusBg(int normal) {
        float r = Ui.dp(this, Ui.RADIUS);
        StateListDrawable s = new StateListDrawable();
        GradientDrawable f = Ui.rounded(Ui.SURFACE, r);
        f.setStroke(Ui.dp(this, Ui.RING), accent);
        s.addState(new int[]{android.R.attr.state_focused}, f);
        s.addState(new int[]{android.R.attr.state_pressed}, f);
        s.addState(new int[]{}, Ui.rounded(normal, r));
        return s;
    }

    private TextView railItem(String label, View.OnClickListener click) {
        TextView t = Ui.text(this, label, 15, Ui.MUTED);
        t.setId(View.generateViewId());
        t.setFocusable(true);
        t.setClickable(true);
        Ui.oneLine(t);
        t.setGravity(Gravity.CENTER_VERTICAL);
        t.setPadding(Ui.dp(this, Ui.S2), 0, Ui.dp(this, Ui.S1), 0);
        t.setBackground(focusBg(0));
        t.setOnClickListener(click);
        t.setOnFocusChangeListener(new View.OnFocusChangeListener() {
            @Override
            public void onFocusChange(View v, boolean has) {
                styleRail();
            }
        });
        LinearLayout.LayoutParams lp = apple ? new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT)
                : new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, sidebar ? 40 : Ui.S4));
        if (apple) {
            // tabs across the top: DOWN goes to the shelves
            lp.rightMargin = Ui.dp(this, Ui.S1);
            t.setPadding(Ui.dp(this, Ui.S2), 0, Ui.dp(this, Ui.S2), 0);
        }
        if (sidebar) t.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 16 * Ui.FONT_SCALE);
        rail.addView(t, lp);
        return t;
    }

    private void styleRail() {
        if (searchBox == null || shelf == null || accountItem == null) return; // still building
        for (int i = 0; i < navItems.size(); i++) {
            TextView t = navItems.get(i);
            boolean sel = i == selectedNav && searchBox.getVisibility() != View.VISIBLE;
            t.setTextColor(t.isFocused() ? Ui.TEXT : sel ? accent : Ui.MUTED);
        }
        searchItem.setTextColor(searchItem.isFocused() ? Ui.TEXT : searchBox.getVisibility() == View.VISIBLE ? accent : Ui.MUTED);
        accountItem.setTextColor(accountItem.isFocused() ? Ui.TEXT : source.signedIn() ? Ui.GREEN : Ui.MUTED);
        View left = selectedNav >= 0 && searchBox.getVisibility() != View.VISIBLE ? navItems.get(selectedNav) : searchItem;
        shelf.setNextFocusLeftId(left.getId());
        int up = searchBox.getVisibility() == View.VISIBLE ? searchBox.getId() : detailUpTarget();
        // apple: UP from the shelves goes back to the tab row
        if (apple && up == View.NO_ID) up = left.getId();
        shelf.setNextFocusUpId(up);
        if (apple) {
            for (TextView t : navItems) t.setNextFocusDownId(shelf.getId());
            searchItem.setNextFocusDownId(searchBox.getVisibility() == View.VISIBLE ? searchBox.getId() : shelf.getId());
            accountItem.setNextFocusDownId(shelf.getId());
        }
    }


    /** Loads the signed-in Twitch followed-live list into the left sidebar. */
    private void refreshFollowedSidebar() {
        if (followedList == null || !"twitch".equals(source.id())) return;
        final int gen = ++followedGen;
        io.execute(new Runnable() {
            @Override
            public void run() {
                final List<Item> items = source.sidebarFollowedChannels();
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (gen != followedGen || isFinishing()) return;
                        bindFollowedSidebar(items);
                    }
                });
            }
        });
    }


    /**
     * Twitch only: nav moves into a compact top bar, and the followed-channels list becomes a full-height
     * left pane beside the shelves. Other services keep their theme layout.
     */
    private void arrangeTwitchLayout(Context c, LinearLayout row, LinearLayout rail, LinearLayout brand, View bar) {
        twitchLayout = true;
        ViewGroup rowParent = (ViewGroup) row.getParent();
        int rowIndex = rowParent.indexOfChild(row);
        rowParent.removeView(row);

        LinearLayout page = new LinearLayout(c);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding(row.getPaddingLeft(), row.getPaddingTop(), row.getPaddingRight(), row.getPaddingBottom());
        row.setPadding(0, 0, 0, 0);
        row.setOrientation(LinearLayout.HORIZONTAL);

        LinearLayout top = new LinearLayout(c);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.setPadding(Ui.dp(c, 4), 0, Ui.dp(c, 4), 0);

        rail.removeView(brand);
        rail.removeView(bar);
        top.addView(brand, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT));

        List<TextView> navs = new ArrayList<>();
        navs.add(searchItem);
        navs.addAll(navItems);
        for (TextView t : navs) {
            rail.removeView(t);
            t.setGravity(Gravity.CENTER);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, Ui.dp(c, 36));
            lp.leftMargin = Ui.dp(c, 6);
            top.addView(t, lp);
        }
        View gap = new View(c);
        top.addView(gap, new LinearLayout.LayoutParams(0, 1, 1));
        rail.removeView(accountItem);
        accountItem.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, Ui.dp(c, 36));
        alp.rightMargin = Ui.dp(c, 4);
        top.addView(accountItem, alp);

        if (followedScroll != null && followedScroll.getParent() == rail) rail.removeView(followedScroll);
        if (railSpacer != null && railSpacer.getParent() == rail) rail.removeView(railSpacer);

        LinearLayout side = new LinearLayout(c);
        side.setOrientation(LinearLayout.VERTICAL);
        side.setBackground(Ui.rounded(Ui.CARD_FILL, Ui.dp(c, Math.max(Ui.RADIUS, 8))));
        side.setPadding(Ui.dp(c, 6), Ui.dp(c, 8), Ui.dp(c, 6), Ui.dp(c, 8));
        if (followedScroll != null) {
            followedScroll.setVisibility(View.VISIBLE);
            side.addView(followedScroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }
        LinearLayout.LayoutParams sideLp = new LinearLayout.LayoutParams(Ui.dp(c, 240), ViewGroup.LayoutParams.MATCH_PARENT);
        sideLp.rightMargin = Ui.dp(c, 12);
        row.addView(side, sideLp);

        page.addView(top, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(c, 46)));
        page.addView(row, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        rowParent.addView(page, rowIndex, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    private void bindFollowedSidebar(List<Item> items) {
        if (followedList == null) return;
        followedList.removeAllViews();
        followedScroll.setVisibility(View.VISIBLE);
        if (railSpacer != null) railSpacer.setVisibility(View.GONE);
        if (!source.signedIn()) {
            TextView sign = Ui.text(this, "Sign in to see followed channels", 13, Ui.TEXT);
            sign.setFocusable(true);
            sign.setClickable(true);
            sign.setPadding(Ui.dp(this, 8), Ui.dp(this, 10), Ui.dp(this, 8), Ui.dp(this, 10));
            sign.setBackground(focusBg(0));
            sign.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { account(); }
            });
            followedList.addView(sign);
            return;
        }
        int liveCount = 0;
        if (items != null) for (Item it : items) if (it.kind == Item.LIVE) liveCount++;
        TextView head = Ui.kicker(this, liveCount > 0 ? ("FOLLOWED · " + liveCount + " LIVE") : "FOLLOWED CHANNELS", 11, Ui.MUTED);
        head.setPadding(Ui.dp(this, 8), Ui.dp(this, 2), Ui.dp(this, 6), Ui.dp(this, 4));
        followedList.addView(head);
        if (items == null || items.isEmpty()) {
            TextView empty = Ui.text(this, "No followed channels", 13, Ui.MUTED);
            empty.setPadding(Ui.dp(this, 8), Ui.dp(this, 6), Ui.dp(this, 6), Ui.dp(this, 6));
            followedList.addView(empty);
            return;
        }
        boolean offlineHead = false;
        for (final Item it : items) {
            boolean live = it.kind == Item.LIVE;
            if (!live && !offlineHead) {
                offlineHead = true;
                TextView oh = Ui.kicker(this, "OFFLINE", 11, Ui.MUTED);
                oh.setPadding(Ui.dp(this, 8), Ui.dp(this, 8), Ui.dp(this, 6), Ui.dp(this, 2));
                followedList.addView(oh);
            }
            followedList.addView(followedRow(it, live), new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, live ? 42 : 36)));
        }
    }

    private View followedRow(final Item it, final boolean live) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setFocusable(true);
        row.setClickable(true);
        row.setPadding(Ui.dp(this, 6), 0, Ui.dp(this, 6), 0);
        row.setBackground(focusBg(0));
        row.setTag(live);

        final TextView avatar = Ui.text(this, it.title.isEmpty() ? "?" : it.title.substring(0, 1).toUpperCase(Locale.ROOT), 12, Ui.TEXT);
        avatar.setGravity(Gravity.CENTER);
        GradientDrawable circle = new GradientDrawable();
        circle.setShape(GradientDrawable.OVAL);
        circle.setColor(0xFF3A2A55);
        avatar.setBackground(circle);
        int av = Ui.dp(this, 28);
        row.addView(avatar, new LinearLayout.LayoutParams(av, av));
        if (it.avatar != null && !it.avatar.isEmpty()) {
            final String url = it.avatar;
            avatar.setTag(url);
            Bitmap bmp = avatarCache.get(url);
            if (bmp != null) setAvatar(avatar, bmp, live);
            else loadAvatar(url);
        }
        if (!live) avatar.setAlpha(0.55f);

        LinearLayout text = new LinearLayout(this);
        text.setOrientation(LinearLayout.VERTICAL);
        text.setPadding(Ui.dp(this, 8), 0, Ui.dp(this, 4), 0);
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        TextView name = Ui.text(this, it.title, 14, live ? Ui.TEXT : Ui.MUTED);
        name.setTypeface(name.getTypeface(), android.graphics.Typeface.BOLD);
        Ui.oneLine(name);
        top.addView(name, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        if (live) {
            String viewers = it.badge == null ? "" : it.badge.replace("LIVE · ", "");
            TextView count = Ui.text(this, "● " + viewers, 12, 0xFFE91916);
            top.addView(count);
        } else {
            top.addView(Ui.text(this, "Offline", 11, Ui.MUTED));
        }
        text.addView(top);
        if (live) {
            String game = it.subtitle == null ? "" : it.subtitle;
            int dot = game.indexOf(" · ");
            if (dot > 0) game = game.substring(0, dot);
            TextView g = Ui.text(this, game, 11, Ui.MUTED);
            Ui.oneLine(g);
            text.addView(g);
        }
        row.addView(text, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        row.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (live) play(it);
                else onClickItem(it);
            }
        });
        return row;
    }

    /** Small profile pictures for the followed-channels sidebar: ~64px, up to 128 kept (well under 2 MB). */
    private final android.util.LruCache<String, Bitmap> avatarCache = new android.util.LruCache<>(128);
    private final java.util.concurrent.ExecutorService avatarIo = java.util.concurrent.Executors.newFixedThreadPool(3);
    private final java.util.HashSet<String> avatarPending = new java.util.HashSet<>();

    /** Downloads one avatar off the main thread and applies it to every sidebar row still waiting for that URL. */
    private void loadAvatar(final String url) {
        if (!avatarPending.add(url)) return;
        avatarIo.execute(new Runnable() {
            @Override public void run() {
                final Bitmap bmp = decodeAvatar(url);
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        avatarPending.remove(url);
                        if (bmp == null || isFinishing() || followedList == null) return;
                        avatarCache.put(url, bmp);
                        applyAvatar(followedList, url, bmp);
                    }
                });
            }
        });
    }

    private void applyAvatar(ViewGroup group, String url, Bitmap bmp) {
        for (int i = 0; i < group.getChildCount(); i++) {
            View v = group.getChildAt(i);
            if (v instanceof ViewGroup) applyAvatar((ViewGroup) v, url, bmp);
            else if (v instanceof TextView && url.equals(v.getTag())) {
                Object live = ((View) v.getParent()).getTag();
                setAvatar((TextView) v, bmp, Boolean.TRUE.equals(live));
            }
        }
    }

    private static Bitmap decodeAvatar(String url) {
        try {
            byte[] data = Http.get(url, null);
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(data, 0, data.length, o);
            int sample = 1;
            while (Math.max(o.outWidth, o.outHeight) / (sample * 2) >= 64) sample *= 2;
            o = new BitmapFactory.Options();
            o.inSampleSize = sample;
            return BitmapFactory.decodeByteArray(data, 0, data.length, o);
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    private void setAvatar(TextView avatar, Bitmap bmp, boolean live) {
        int side = Math.min(bmp.getWidth(), bmp.getHeight());
        Bitmap sq = Bitmap.createBitmap(bmp, (bmp.getWidth() - side) / 2, (bmp.getHeight() - side) / 2, side, side);
        Bitmap out = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888);
        android.graphics.Canvas canvas = new android.graphics.Canvas(out);
        android.graphics.Paint paint = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        canvas.drawCircle(side / 2f, side / 2f, side / 2f, paint);
        paint.setXfermode(new android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.SRC_IN));
        canvas.drawBitmap(sq, 0, 0, paint);
        avatar.setText("");
        avatar.setBackground(new BitmapDrawable(getResources(), out));
        avatar.setAlpha(live ? 1f : 0.55f);
    }

    private View lastSidebarFocus;

    private boolean sidebarRowFocusable(View v) {
        return v != null && v.isFocusable() && v.getVisibility() == View.VISIBLE;
    }

    private View firstSidebarRow() {
        if (followedList == null) return null;
        for (int i = 0; i < followedList.getChildCount(); i++) {
            View v = followedList.getChildAt(i);
            if (sidebarRowFocusable(v)) return v;
        }
        return null;
    }

    /** The sidebar row to focus from a shelf: the last one focused there if it is still present, else the first. */
    private View sidebarFocusTarget() {
        if (followedScroll == null || followedScroll.getVisibility() != View.VISIBLE) return null;
        if (lastSidebarFocus != null && lastSidebarFocus.getParent() == followedList && sidebarRowFocusable(lastSidebarFocus)) {
            return lastSidebarFocus;
        }
        return firstSidebarRow();
    }

    private void updateAccountItem() {
        String label = !source.signedIn() ? "Sign in"
                : !source.profileName().isEmpty() ? source.profileName()
                : source.accountLabel().isEmpty() ? "Account · signed in" : source.accountLabel();
        accountItem.setText(label);
        // the all-services search has no account of its own
        accountItem.setVisibility(source.id().equals("all") ? View.GONE : View.VISIBLE);
        styleRail();
    }

    // --------------------------------------------------------------------------------- navigation

    /** Section name in the header, with the ads line on the services that still have them. */
    private String crumbLine(String section) {
        String note = com.goomero.cleartv.AdsNote.of(source.id());
        return (source.name() + " · " + section + (note == null ? "" : " · " + note)).toUpperCase(Locale.ROOT);
    }

    private void selectNav(int idx) {
        showPhoneCard(false);
        browse.section();
        final Source.Nav nav = source.navs().get(idx);
        selectedNav = idx;
        if (idx == 0) refreshFollowedSidebar();
        stack.clear();
        searchBox.setVisibility(View.GONE);
        navTitle = nav.label;
        styleRail();
        final boolean first = idx == 0;
        load(nav.label, new Loader() {
            @Override
            public Item.Page run() throws IOException {
                // the section chosen now: selectedNav may already be -1 (search opened) when this runs
                Item.Page p = source.load(nav);
                if (first) PageCache.put(ServiceActivity.this, source.id(), p);
                return first ? withContinue(p) : p;
            }
        }, false, first ? BrowseLoad.Kind.CACHE : BrowseLoad.Kind.FRESH);
        // the first section opens instantly from the copy saved last time (or preloaded at start); the fresh
        // rows replace it in place when they arrive. A failed refresh keeps this copy.
        if (first) {
            Item.Page cached = PageCache.get(this, source.id());
            if (cached != null && !cached.isEmpty() && browse.noteShown(browse.generation())) {
                show(withContinue(cached), null, 0, 0);
            }
        }
    }

    /**
     * The first section with this service's Continue watching row on top: the same saved progress as home's row
     * (ClearTV's own first, then the signed-in account's history), only this service's titles. The page itself
     * (and the copy PageCache keeps) stays without it, so the row is always fresh.
     */
    private Item.Page withContinue(Item.Page raw) {
        Item.Shelf row = continueShelf(raw);
        continueRow = row;
        if (raw == null || row == null) return raw;
        Item.Page p = new Item.Page();
        p.shelves.add(row);
        p.shelves.addAll(raw.shelves);
        p.more = raw.more;
        p.moreExtendsGrid = raw.moreExtendsGrid;
        p.empty = raw.empty;
        p.detail = raw.detail;
        p.seasons.addAll(raw.seasons);
        p.season = raw.season;
        p.grid = raw.grid >= 0 ? raw.grid + 1 : -1;
        return p;
    }

    /** {@code page}: the section below it; the account's history is left out when the page has it as its own row. */
    private Item.Shelf continueShelf(Item.Page page) {
        String svc = source.id();
        if (svc.equals("all")) return null;
        List<Item> items = new ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        java.util.Set<String> own = new java.util.HashSet<>();
        if (page != null) for (Item.Shelf sh : page.shelves) if (sh.mixed && sh != continueRow) for (Item i : sh.items) own.add(i.id);
        for (Library.Entry e : Library.continueWatching(this)) {
            if (!e.service.equals(svc) || !seen.add(e.item.id)) continue;
            e.item.progress = e.progress();
            items.add(e.item);
        }
        int n = 0;
        for (Item it : Library.history(this, svc)) {
            if (n++ >= 6 || items.size() >= Library.MAX_PROGRESS) break;
            if (!own.contains(it.id) && seen.add(it.id)) items.add(it);
        }
        return items.isEmpty() ? null : new Item.Shelf("Continue watching", items);
    }

    /** Back from the player on the first section: the Continue watching row shows the new position. */
    @Override
    protected void onRestart() {
        super.onRestart();
        refreshContinue();
        applyHiddenChanges();
        refreshFollowedSidebar();
    }

    /** Rebuilds the Continue watching row of the first section when it is on screen. */
    private void refreshContinue() {
        Item.Page p = current;
        if (p == null || selectedNav != 0 || !stack.isEmpty() || p.detail != null) return;
        Item.Shelf old = continueRow;
        boolean had = old != null && !p.shelves.isEmpty() && p.shelves.get(0) == old;
        Item.Shelf row = continueShelf(p);
        if (!had && row == null) return;
        int fr = shelf.focusRow(), fc = shelf.focusCol();
        if (had) p.shelves.remove(0);
        if (row != null) p.shelves.add(0, row);
        int delta = (row != null ? 1 : 0) - (had ? 1 : 0);
        if (p.grid >= 0) p.grid += delta;
        continueRow = row;
        // the row on top: focus stays on it (first tile, the title just watched); else on the same tile below
        if (had && fr == 0) fc = 0;
        else fr = Math.max(0, fr + delta);
        shelf.setPage(p, fr, fc);
    }

    private interface Loader {
        Item.Page run() throws IOException;
    }

    /** Loads a page in the background; {@code push} keeps the current page for BACK. */
    private void load(String pageTitle, Loader loader, boolean push) {
        load(pageTitle, loader, push, BrowseLoad.Kind.FRESH);
    }

    /** Loads a page. {@code kind} says whether a placeholder (cache or partial rows) is already on screen. */
    private void load(final String pageTitle, final Loader loader, final boolean push, final BrowseLoad.Kind kind) {
        final int gen = browse.begin(kind);
        if (push && current != null) {
            PageState ps = new PageState(navTitle, current);
            ps.row = shelf.focusRow();
            ps.col = shelf.focusCol();
            stack.add(ps);
            searchBox.setVisibility(View.GONE); // an opened page (series, channel) covers the search box
        }
        navTitle = pageTitle;
        crumb.setText(crumbLine(pageTitle));
        showStatus("Loading…");
        shelf.setPage(new Item.Page(), 0, 0);
        boolean keepFocus = actionsRow.hasFocus() || seasonRow.hasFocus();
        showDetail(null, null);
        if (keepFocus) shelf.requestFocus();
        current = null;
        io.execute(new Runnable() {
            @Override
            public void run() {
                Item.Page p;
                String err = null;
                try {
                    p = loader.run();
                } catch (IOException e) {
                    Log.w(TAG, source.id() + " " + pageTitle + ": " + e.getMessage());
                    p = null;
                    err = message(e);
                }
                final Item.Page page = p;
                final String error = err;
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        if (isFinishing()) return;
                        BrowseLoad.Arrival arrival = browse.arrive(gen, page != null);
                        if (arrival == BrowseLoad.Arrival.DROP || arrival == BrowseLoad.Arrival.KEEP) return;
                        if (arrival == BrowseLoad.Arrival.FAIL) {
                            showStatus(error != null ? error : "Couldn't load the rest.");
                            return;
                        }
                        if (arrival == BrowseLoad.Arrival.REPLACE) show(page, null, shelf.focusRow(), shelf.focusCol());
                        else show(page, error, 0, 0);
                    }
                });
            }
        });
    }

    private static String message(IOException e) {
        if (e instanceof java.net.UnknownHostException || e instanceof java.net.SocketTimeoutException
                || e instanceof java.net.ConnectException) return "Not reachable. Check the connection.";
        if (e instanceof Http.Error) return "The service answered " + ((Http.Error) e).code + ". Try again later.";
        String m = e.getMessage();
        return m == null ? "Something went wrong." : m;
    }

    private void show(Item.Page page, String error, int row, int col) {
        current = page;
        if (page != null && page.detail != null) browse.detail();
        else if (stack.isEmpty()) {
            if (selectedNav < 0) browse.search();
            else browse.section();
        }
        showDetail(page == null ? null : page.detail, page);
        if (page == null) {
            showStatus(error);
            shelf.setPage(new Item.Page(), 0, 0);
            return;
        }
        dropHidden(page);
        shelf.setPage(page, row, col);
        // a first part with only a row or two (Live TV): bring the next rows without waiting for focus
        if (page.more != null && shelf.nearEnd()) onNearEnd();
        if (page.isEmpty()) {
            showStatus(page.empty);
            title.setText("");
            meta.setText("");
            desc.setText("");
        } else {
            status.setVisibility(View.GONE);
            if (!rail.hasFocus() && !searchBox.hasFocus() && !panel.isShowing() && codeCard == null && detail == null) shelf.requestFocus();
        }
        if (detail != null) {
            showDetailText();
            if (page.isEmpty()) status.setVisibility(View.GONE);
            if (!rail.hasFocus() && !panel.isShowing() && codeCard == null) {
                if (!actionButtons.isEmpty()) actionButtons.get(0).requestFocus();
                else if (!shelf.isEmpty()) shelf.requestFocus();
            }
        }
        if (!shelf.hasFocus() && !rail.hasFocus() && !searchBox.hasFocus() && !panel.isShowing() && codeCard == null
                && !actionsRow.hasFocus() && !seasonRow.hasFocus()) {
            (selectedNav >= 0 ? navItems.get(selectedNav) : searchItem).requestFocus();
        }
    }

    private void showStatus(String s) {
        status.setText(s == null ? "" : s.toUpperCase(Locale.ROOT));
        status.setVisibility(View.VISIBLE);
    }

    private static final int VOICE_REQ = 4711;

    /**
     * The remote's voice/search key: Android's speech recognizer when this TV offers one to apps, else the
     * keyboard (Fire OS often keeps the mic for Alexa, so the keyboard is the usual fallback).
     */
    private void voiceSearch() {
        Intent v = new Intent(android.speech.RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
        v.putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE_MODEL, android.speech.RecognizerIntent.LANGUAGE_MODEL_WEB_SEARCH);
        v.putExtra(android.speech.RecognizerIntent.EXTRA_PROMPT, "Search " + source.name());
        if (v.resolveActivity(getPackageManager()) != null) {
            try {
                startActivityForResult(v, VOICE_REQ);
                return;
            } catch (android.content.ActivityNotFoundException ignored) {
            }
        }
        Toast.makeText(this, "Voice search isn't available on this TV. Type your search instead.", Toast.LENGTH_SHORT).show();
        openSearch();
    }

    @Override
    protected void onActivityResult(int req, int result, Intent data) {
        super.onActivityResult(req, result, data);
        if (req != VOICE_REQ) return;
        java.util.ArrayList<String> r = data == null ? null : data.getStringArrayListExtra(android.speech.RecognizerIntent.EXTRA_RESULTS);
        openSearch();
        if (result == RESULT_OK && r != null && !r.isEmpty()) {
            searchBox.setText(r.get(0));
            runSearch();
        }
    }

    private void openSearch() {
        stack.clear();
        browse.search();
        selectedNav = -1;
        searchBox.setVisibility(View.VISIBLE);
        styleRail();
        crumb.setText(crumbLine("Search"));
        showPhoneCard(true);
        searchBox.requestFocus();
        InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
        if (imm != null) imm.showSoftInput(searchBox, InputMethodManager.SHOW_IMPLICIT);
    }

    /** While search is open: the phone page's QR in the corner, for typing the query on a phone. */
    private void showPhoneCard(boolean show) {
        if (show && phoneCard == null) {
            phoneCard = new com.goomero.cleartv.PhoneCard(this, accent, true, "Scan to type your search on your phone.");
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM | Gravity.END);
            lp.setMargins(0, 0, Ui.dp(this, Ui.SAFE_X), Ui.dp(this, Ui.SAFE_Y));
            root.addView(phoneCard, lp);
        } else if (!show && phoneCard != null) {
            root.removeView(phoneCard);
            phoneCard = null;
        }
    }

    private View phoneCard;

    private void runSearch() {
        final String q = searchBox.getText().toString().trim();
        if (q.isEmpty()) return;
        showPhoneCard(false);
        InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
        if (imm != null) imm.hideSoftInputFromWindow(searchBox.getWindowToken(), 0);
        stack.clear();
        shelf.requestFocus();
        load("Search: " + q, new Loader() {
            @Override
            public Item.Page run() throws IOException {
                return source.search(q);
            }
        }, false);
    }

    // ---------------------------------------------------------------------------- ShelfView.Listener

    @Override
    public void onFocusItem(Item it) {
        if (preview != null) preview.focus(it);
        if (detail != null) {
            // on a title page the show stays the title; the focused episode fills the lines under it
            if (!shelf.hasFocus()) return;
            meta.setText((it.title + (it.subtitle.isEmpty() ? "" : " · " + it.subtitle)).toUpperCase(Locale.ROOT));
            desc.setText(it.description.isEmpty() ? detail.synopsis : it.description);
            return;
        }
        title.setText(it.title);
        meta.setText(it.subtitle.toUpperCase(Locale.ROOT));
        desc.setText(it.description);
        if (apple || sidebar) {
            // the focused tile's artwork fills the backdrop (landscape art, centre-cropped to the wide area)
            focusArt = it.image == null || it.image.isEmpty() ? null : it.image;
            if (focusArt == null) hero.setImageDrawable(null);
            refreshHero();
        }
    }

    // ------------------------------------------------------------------------------- title page

    /** Header, buttons, season selector and artwork of a title page; hides them for browse pages. */
    private void showDetail(Item.Detail d, final Item.Page page) {
        detail = d;
        actionButtons.clear();
        actionsRow.removeAllViews();
        seasonRow.removeAllViews();
        if (d == null) {
            heroBox.setVisibility(apple || sidebar ? View.VISIBLE : View.GONE);
            actionsRow.setVisibility(View.GONE);
            seasonScroll.setVisibility(View.GONE);
            Ui.lines(desc, 2);
            textRightMargin(apple ? 380 : sidebar ? 240 : Ui.S3);
            styleRail();
            return;
        }
        // the text column stops where the artwork begins
        textRightMargin(apple ? 380 : sidebar ? 240 : 300);
        Ui.lines(desc, page != null && !page.seasons.isEmpty() ? 2 : 3);
        heroBox.setVisibility(View.VISIBLE);
        hero.setImageBitmap(null);
        refreshHero();
        if (d.play != null) {
            final Item play = d.play;
            addAction("▶  " + d.playLabel, accent, new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    play(play);
                }
            });
        }
        if (d.trailer != null) {
            final Item trailer = d.trailer;
            addAction("Trailer", Ui.TEXT, new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    play(trailer);
                }
            });
        }
        if (d.watchlist != Item.Detail.WL_NONE) {
            addAction(d.watchlist == Item.Detail.WL_REMOVE ? "✓  In watchlist" : "+  Watchlist", Ui.TEXT, new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    toggleWatchlist();
                }
            });
        }
        if (d.play == null && !d.note.isEmpty()) {
            TextView n = Ui.kicker(this, d.note, 12, Ui.MUTED);
            Ui.oneLine(n);
            n.setPadding(Ui.dp(this, Ui.S1), 0, 0, 0);
            actionsRow.addView(n);
        }
        actionsRow.setVisibility(actionsRow.getChildCount() > 0 ? View.VISIBLE : View.GONE);
        if (page != null && page.seasons.size() > 1) {
            for (int i = 0; i < page.seasons.size(); i++) {
                final int idx = i;
                final Item.Season season = page.seasons.get(i);
                TextView chip = Ui.text(this, season.label, 14, i == page.season ? accent : Ui.MUTED);
                chip.setId(View.generateViewId());
                chip.setFocusable(true);
                chip.setClickable(true);
                Ui.oneLine(chip);
                chip.setGravity(Gravity.CENTER);
                chip.setPadding(Ui.dp(this, Ui.S2), 0, Ui.dp(this, Ui.S2), 0);
                chip.setBackground(focusBg(i == page.season ? Ui.SURFACE : 0));
                chip.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        pickSeason(page, idx, season);
                    }
                });
                chip.setOnFocusChangeListener(new View.OnFocusChangeListener() {
                    @Override
                    public void onFocusChange(View v, boolean has) {
                        if (has) showDetailText();
                    }
                });
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, Ui.dp(this, Ui.S4));
                lp.rightMargin = Ui.dp(this, Ui.S1);
                seasonRow.addView(chip, lp);
            }
            seasonScroll.setVisibility(View.VISIBLE);
        } else {
            seasonScroll.setVisibility(View.GONE);
        }
        // D-pad: buttons -> seasons -> grid, and back up the same way
        int down = seasonScroll.getVisibility() == View.VISIBLE && seasonRow.getChildCount() > 0
                ? seasonRow.getChildAt(Math.max(0, Math.min(page.season, seasonRow.getChildCount() - 1))).getId() : shelf.getId();
        for (TextView b : actionButtons) b.setNextFocusDownId(down);
        for (int i = 0; i < seasonRow.getChildCount(); i++) {
            seasonRow.getChildAt(i).setNextFocusDownId(shelf.getId());
            if (!actionButtons.isEmpty()) seasonRow.getChildAt(i).setNextFocusUpId(actionButtons.get(0).getId());
        }
        styleRail();
    }

    private void textRightMargin(int dpRight) {
        for (View v : new View[]{title, meta, desc}) {
            LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) v.getLayoutParams();
            int px = Ui.dp(this, dpRight);
            if (lp.rightMargin != px) {
                lp.rightMargin = px;
                v.setLayoutParams(lp);
            }
        }
    }

    private int detailUpTarget() {
        if (detail == null || seasonRow == null) return View.NO_ID;
        if (seasonScroll.getVisibility() == View.VISIBLE && seasonRow.getChildCount() > 0) {
            int sel = current == null ? 0 : Math.max(0, Math.min(current.season, seasonRow.getChildCount() - 1));
            return seasonRow.getChildAt(sel).getId();
        }
        return actionButtons.isEmpty() ? View.NO_ID : actionButtons.get(0).getId();
    }

    private void showDetailText() {
        if (detail == null) return;
        title.setText(detail.title);
        meta.setText(detail.meta.toUpperCase(Locale.ROOT));
        desc.setText(detail.synopsis);
    }

    private void addAction(String label, int color, View.OnClickListener click) {
        TextView b = Ui.text(this, label, 15, color);
        b.setId(View.generateViewId());
        b.setFocusable(true);
        b.setClickable(true);
        Ui.oneLine(b);
        b.setGravity(Gravity.CENTER);
        b.setPadding(Ui.dp(this, Ui.S3), 0, Ui.dp(this, Ui.S3), 0);
        b.setBackground(focusBg(Ui.BAR));
        b.setOnClickListener(click);
        b.setOnFocusChangeListener(new View.OnFocusChangeListener() {
            @Override
            public void onFocusChange(View v, boolean has) {
                if (has) showDetailText();
            }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT);
        lp.rightMargin = Ui.dp(this, Ui.S1);
        actionsRow.addView(b, lp);
        actionButtons.add(b);
    }

    private void refreshHero() {
        if (heroImages == null) return;
        String url = detail != null ? detail.image : focusArt;
        if (url == null || url.isEmpty()) return;
        Bitmap b = heroImages.get(url);
        if (b != null) hero.setImageBitmap(b);
    }

    /** Where the backdrop goes: classic top-right artwork, apple full-bleed top half, rail a banner beside the sidebar. */
    private FrameLayout.LayoutParams heroParams() {
        if (apple) return new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 420), Gravity.TOP);
        if (sidebar) {
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 196), Gravity.TOP);
            lp.leftMargin = Ui.dp(this, Ui.SAFE_X - 8 + 212 + Ui.S3);
            lp.rightMargin = Ui.dp(this, Ui.SAFE_X - 24);
            lp.topMargin = Ui.dp(this, Ui.SAFE_Y);
            return lp;
        }
        return new FrameLayout.LayoutParams(Ui.dp(this, 520), Ui.dp(this, 292), Gravity.TOP | Gravity.END);
    }

    /** A season from the selector: episodes already loaded switch in place; otherwise its page loads. */
    private void pickSeason(final Item.Page page, int idx, final Item.Season season) {
        if (idx == page.season) {
            if (!shelf.isEmpty()) shelf.requestFocus();
            return;
        }
        if (season.episodes != null && page.grid >= 0) {
            page.season = idx;
            page.shelves.set(page.grid, season.episodes);
            if (detail != null && !season.episodes.items.isEmpty()) {
                detail.play = season.episodes.items.get(0);
                detail.playLabel = "Play " + Source.shortEpisode(detail.play.title);
            }
            show(page, null, 0, 0);
            seasonRow.getChildAt(idx).requestFocus();
            return;
        }
        if (season.link == null) return;
        load(navTitle, new Loader() {
            @Override
            public Item.Page run() throws IOException {
                return source.openDetail(season.link);
            }
        }, false);
    }

    private void toggleWatchlist() {
        final Item.Detail d = detail;
        if (d == null) return;
        if (d.watchlist == Item.Detail.WL_SIGN_IN) {
            Toast.makeText(this, "Sign in to " + source.name() + " to use your watchlist.", Toast.LENGTH_LONG).show();
            account();
            return;
        }
        io.execute(new Runnable() {
            @Override
            public void run() {
                String msg;
                try {
                    int st = source.toggleWatchlist(d);
                    msg = st == Item.Detail.WL_REMOVE ? "Added to your watchlist" : "Removed from your watchlist";
                } catch (IOException e) {
                    msg = message(e);
                }
                final String m = msg;
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        Toast.makeText(ServiceActivity.this, m, Toast.LENGTH_SHORT).show();
                        if (detail == d && current != null) {
                            int focusIdx = -1;
                            for (int i = 0; i < actionButtons.size(); i++) if (actionButtons.get(i).isFocused()) focusIdx = i;
                            showDetail(d, current);
                            if (focusIdx >= 0 && focusIdx < actionButtons.size()) actionButtons.get(focusIdx).requestFocus();
                        }
                    }
                });
            }
        });
    }

    @Override
    public void onClickItem(final Item it) {
        // a tile from another service (all-services search) opens in that service's own screen
        if (it.service != null && !it.service.equals(source.id())) {
            openInService(this, it.service, it);
            return;
        }
        if (source.opensDetail(it)) {
            load(it.title, new Loader() {
                @Override
                public Item.Page run() throws IOException {
                    return source.openDetail(it);
                }
            }, true);
            return;
        }
        if (it.kind == Item.VIDEO || it.kind == Item.LIVE) {
            play(it);
            return;
        }
        load(it.title, new Loader() {
            @Override
            public Item.Page run() throws IOException {
                return source.open(it);
            }
        }, true);
    }

    @Override
    public void onNearEnd() {
        if (current == null || current.more == null || !browse.startPaging(current.more)) return;
        final String token = browse.pagingToken();
        final Item.Page target = current;
        current.more = null;
        final int gen = browse.generation();
        io.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    final Item.Page more = source.more(token);
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            if (!browse.finishPaging(gen) || more == null || current != target) return;
                            target.more = more.more;
                            dropHidden(more);
                            if (more.moreExtendsGrid && target.grid >= 0 && target.grid == target.shelves.size() - 1) {
                                // a long feed (history, subscriptions): the new tiles continue the grid
                                List<Item> add = new java.util.ArrayList<>();
                                for (Item.Shelf s : more.shelves) add.addAll(s.items);
                                target.shelves.get(target.grid).items.addAll(add);
                                shelf.appendGrid(add);
                            } else {
                                target.shelves.addAll(more.shelves);
                                shelf.append(more);
                            }
                            if (!target.isEmpty()) status.setVisibility(View.GONE);
                            // the part brought too little to scroll into (or nothing ClearTV shows): fetch the next
                            if (target.more != null && shelf.nearEnd()) onNearEnd();
                        }
                    });
                } catch (IOException e) {
                    Log.w(TAG, "more rows: " + e.getMessage());
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            if (browse.finishPaging(gen) && current == target) target.more = token;
                        }
                    });
                }
            }
        });
    }

    /** Rows already loading their next tiles. */
    private final java.util.Set<Item.Shelf> rowsLoading = new java.util.HashSet<>();

    @Override
    public void onRowNearEnd(final Item.Shelf row) {
        if (row.more == null || rowsLoading.contains(row)) return;
        rowsLoading.add(row);
        final String token = row.more;
        final int gen = browse.generation();
        io.execute(new Runnable() {
            @Override
            public void run() {
                Item.Shelf got = null;
                boolean failed = false;
                try {
                    got = source.moreRow(token);
                } catch (IOException e) {
                    failed = true;
                    Log.w(TAG, "more tiles: " + e.getMessage());
                }
                final Item.Shelf more = got;
                final boolean ioError = failed;
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        rowsLoading.remove(row);
                        BrowseLoad.Row end = browse.finishRow(gen, ioError, more == null);
                        if (end == BrowseLoad.Row.DROP || end == BrowseLoad.Row.RETRY) return;
                        if (end == BrowseLoad.Row.END) {
                            row.more = null;
                            return;
                        }
                        // skip tiles the row already has (services repeat a few across pages)
                        java.util.Set<String> have = new java.util.HashSet<>();
                        for (Item i : row.items) have.add(i.id);
                        List<HiddenChannels.Entry> hid = HiddenChannels.all(ServiceActivity.this);
                        for (Item i : more.items) if (have.add(i.id) && !isHidden(i, hid)) row.items.add(i);
                        row.more = more.more;
                        shelf.rowGrew(row);
                    }
                });
            }
        });
    }

    private void play(final Item it) {
        final long pressed = android.os.SystemClock.uptimeMillis();
        if (it.kind == Item.LIVE) LiveLists.watched(this, source.id(), it);
        // Continue watching is a mix of unrelated titles: nothing from it plays next
        Item.Shelf from = shelfOf(it);
        final java.util.List<Item> queue = Launcher.after(from != null && from == continueRow ? null : from, it);
        long saved = it.kind == Item.LIVE ? 0 : Library.resumeAt(this, source.id(), it.id);
        if (saved <= 0) {
            Toast.makeText(this, "Opening " + (it.title.isEmpty() ? "video" : it.title) + "…", Toast.LENGTH_SHORT).show();
            Launcher.play(this, source, it, queue, pressed);
            return;
        }
        // partly watched: ask, in ClearTV's own panel
        menuItem = null;
        panel.show(it.title, new String[]{"Resume from " + Launcher.clock(saved), "Start over"}, new com.goomero.cleartv.Panel.OnPick() {
            @Override
            public void onPick(int which) {
                Launcher.play(ServiceActivity.this, source, it, queue, android.os.SystemClock.uptimeMillis(), which == 1);
            }
        });
    }

    /** The row on the current page holding {@code it} (the episode grid on a title page). */
    private Item.Shelf shelfOf(Item it) {
        if (current == null) return null;
        for (Item.Shelf s : current.shelves) if (s.items.contains(it)) return s;
        // Play on a title page starts an episode of the grid (or the first one)
        if (current.grid >= 0 && current.grid < current.shelves.size()) return current.shelves.get(current.grid);
        return null;
    }

    // -------------------------------------------------------------------------------------- account

    private void account() {
        if (source.id().equals("all")) return;
        if (source.signedIn()) {
            String who = !source.profileName().isEmpty() ? "Watching as " + source.profileName()
                    : source.accountLabel().isEmpty() ? "Signed in" : "Signed in as " + source.accountLabel();
            final java.util.List<String> rows = new java.util.ArrayList<>();
            rows.add(who);
            if (source.hasProfiles()) {
                rows.add("Switch profile");
                rows.add("Ask for a profile every time: " + (source.askProfile() ? "On" : "Off"));
            }
            rows.add("Sign out of " + source.name());
            rows.add("Cancel");
            menuItem = null;
            panel.show(source.name() + " account", rows.toArray(new String[0]), new Panel.OnPick() {
                @Override
                public void onPick(int which) {
                    String r = rows.get(which);
                    if (r.equals("Switch profile")) showProfiles(false);
                    else if (r.startsWith("Ask for a profile")) {
                        source.setAskProfile(!source.askProfile());
                        Toast.makeText(ServiceActivity.this, source.askProfile() ? "ClearTV will ask who's watching each time"
                                : "ClearTV will use " + (source.profileName().isEmpty() ? "this profile" : source.profileName()), Toast.LENGTH_SHORT).show();
                    } else if (r.startsWith("Sign out")) signOut();
                }
            });
            return;
        }
        startCodeSignIn();
    }

    /** The shared profile picker over the screen ({@code auto}: opened by ClearTV, a lone profile is used silently). */
    private void showProfiles(boolean auto) {
        if (profileCard != null || codeCard != null || !source.hasProfiles()) return;
        profileCard = new ProfileCard(this, source, accent, auto, new ProfileCard.Listener() {
            @Override
            public void onPicked(Source.Profile p) {
                closeProfiles();
                updateAccountItem();
                Toast.makeText(ServiceActivity.this, "Watching as " + p.name, Toast.LENGTH_SHORT).show();
                reload();
            }

            @Override
            public void onClosed() {
                closeProfiles();
            }
        });
        setBehindFocusable(false);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(Ui.dp(this, 800), ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER);
        root.addView(profileCard, lp);
        profileCard.start();
    }

    private void closeProfiles() {
        if (profileCard == null) return;
        profileCard.close();
        profileCard = null;
        setBehindFocusable(true);
        if (!shelf.isEmpty()) shelf.requestFocus();
        else accountItem.requestFocus();
    }

    /** Keeps focus inside a card over the screen. */
    private void setBehindFocusable(boolean on) {
        for (int i = 0; i < root.getChildCount(); i++) {
            View v = root.getChildAt(i);
            if (v == profileCard || !(v instanceof ViewGroup)) continue;
            ((ViewGroup) v).setDescendantFocusability(on ? ViewGroup.FOCUS_AFTER_DESCENDANTS : ViewGroup.FOCUS_BLOCK_DESCENDANTS);
        }
    }

    private void signOut() {
        if (source.id().equals("prime")) WebActivity.clearWebSession(new String[]{PrimeSource.BASE + "/", "https://www.amazon.com/"});
        io.execute(new Runnable() {
            @Override
            public void run() {
                source.signOut();
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        updateAccountItem();
                        Toast.makeText(ServiceActivity.this, "Signed out of " + source.name(), Toast.LENGTH_SHORT).show();
                        reload();
                    }
                });
            }
        });
    }

    private void reload() {
        if (searchBox.getVisibility() == View.VISIBLE && searchBox.length() > 0) runSearch();
        else selectNav(Math.max(0, selectedNav));
    }

    /** The shared QR sign-in card over the screen; it polls and renews its code by itself. */
    private void startCodeSignIn() {
        SignInCard card = new SignInCard(this, source, accent, new SignInCard.Listener() {
            @Override
            public void onSignedIn(Source s) {
                closeCodeCard();
                updateAccountItem();
                String who = s.accountLabel();
                Toast.makeText(ServiceActivity.this, "✓ Signed in to " + s.name() + (who.isEmpty() ? "" : " as " + who),
                        Toast.LENGTH_LONG).show();
                reload();
                refreshFollowedSidebar();
                if (s.hasProfiles()) {
                    profileAsked.add(s.id());
                    showProfiles(true);
                }
            }

            @Override
            public void onSignInFailed(Source s, String message) {
                closeCodeCard();
                if (!message.startsWith("DETAIL:")) {
                    Toast.makeText(ServiceActivity.this, message, Toast.LENGTH_LONG).show();
                    return;
                }
                showSignInError(s, shortDetail(message.substring(7)));
            }
        });
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(Ui.dp(this, 760), ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER);
        root.addView(card, lp);
        card.requestFocus();
        codeCard = card;
        card.start();
    }

    /** A friendly sign-in error with an optional details line (status and error name only, never the raw answer). */
    private void showSignInError(final Source s, final String detail) {
        menuItem = null;
        panel.show("Couldn't get a sign-in code from " + s.name() + ". Please try again in a minute.",
                new String[]{"Try again", "Show details", "Close"}, new Panel.OnPick() {
                    @Override
                    public void onPick(int which) {
                        if (which == 0) startCodeSignIn();
                        else if (which == 1) { menuItem = null; panel.show("Details: " + detail, new String[]{"Try again", "Close"}, new Panel.OnPick() {
                            @Override
                            public void onPick(int w) { if (w == 0) startCodeSignIn(); }
                        });
                        }
                    }
                });
    }

    private static String shortDetail(String raw) {
        java.util.regex.Matcher http = java.util.regex.Pattern.compile("HTTP (\\d{3})").matcher(raw);
        java.util.regex.Matcher err = java.util.regex.Pattern.compile("\"error\"\\s*:\\s*\"([A-Za-z_]{1,40})\"").matcher(raw);
        String d = (http.find() ? "HTTP " + http.group(1) : "") + (err.find() ? (" · " + err.group(1)) : "");
        d = d.replaceFirst("^ · ", "");
        return d.isEmpty() ? (raw.length() > 60 ? raw.substring(0, 60) + "…" : raw) : d;
    }

    private void closeCodeCard() {
        if (codeCard == null) return;
        ((SignInCard) codeCard).close();
        codeCard = null;
        if (!shelf.isEmpty()) shelf.requestFocus();
        else accountItem.requestFocus();
    }

    // ------------------------------------------------------------------------------------------ keys

    @Override
    public boolean dispatchKeyEvent(KeyEvent ev) {
        // any key stops a hover preview at once (focus landing on the next tile may start a new one)
        if (preview != null && ev.getAction() == KeyEvent.ACTION_DOWN && preview.isActive()) {
            preview.stop();
            previewBox.setVisibility(View.GONE);
        }
        if (panel.isShowing() && panel.handleKey(ev)) {
            if (!panel.isShowing()) menuItem = null;
            return true;
        }
        int code = ev.getKeyCode();
        if (codeCard != null) {
            if (code == KeyEvent.KEYCODE_BACK && ev.getAction() == KeyEvent.ACTION_UP) closeCodeCard();
            return true;
        }
        if (profileCard != null) {
            if (profileCard.handleKey(ev)) return true;
            if (code == KeyEvent.KEYCODE_MENU) return true;
            return super.dispatchKeyEvent(ev);
        }
        if ((code == KeyEvent.KEYCODE_SEARCH || code == KeyEvent.KEYCODE_VOICE_ASSIST) && profileCard == null) {
            if (ev.getAction() == KeyEvent.ACTION_UP) voiceSearch();
            return true;
        }
        // >> on a live station: add it to or remove it from this TV's live Favorites
        if (code == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD && shelf.hasFocus() && shelf.focusedItem() != null
                && shelf.focusedItem().kind == Item.LIVE) {
            if (ev.getAction() == KeyEvent.ACTION_DOWN && ev.getRepeatCount() == 0) {
                Item f = shelf.focusedItem();
                boolean now = LiveLists.toggleFavorite(this, source.id(), f);
                Toast.makeText(this, (now ? "★ Added to Favorites: " : "Removed from Favorites: ") + f.title, Toast.LENGTH_SHORT).show();
                reload();
            }
            return true;
        }
        if (ev.getAction() == KeyEvent.ACTION_UP && code == KeyEvent.KEYCODE_MENU) {
            if (shelf.hasFocus() && shelf.focusedItem() != null) onLongClickItem(shelf.focusedItem());
            else showMenu();
            return true;
        }
        if (code == KeyEvent.KEYCODE_MENU) return true;
        if (twitchLayout && ev.getAction() == KeyEvent.ACTION_DOWN && code == KeyEvent.KEYCODE_DPAD_DOWN
                && shelf != null && !shelf.isEmpty()) {
            for (TextView t : navItems) {
                if (t.hasFocus()) {
                    shelf.requestFocus();
                    return true;
                }
            }
            if (accountItem != null && accountItem.hasFocus()) {
                shelf.requestFocus();
                return true;
            }
        }
        if (ev.getAction() == KeyEvent.ACTION_DOWN && code == KeyEvent.KEYCODE_DPAD_DOWN && searchBox.hasFocus() && !shelf.isEmpty()) {
            shelf.requestFocus();
            return true;
        }
        if (ev.getAction() == KeyEvent.ACTION_DOWN && code == KeyEvent.KEYCODE_DPAD_RIGHT && rail.hasFocus()) {
            if (!shelf.isEmpty()) shelf.requestFocus();
            else if (searchBox.getVisibility() == View.VISIBLE) searchBox.requestFocus();
            return true;
        }
        if (twitchLayout && followedList != null && ev.getAction() == KeyEvent.ACTION_DOWN
                && (code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT || code == KeyEvent.KEYCODE_DPAD_UP)) {
            View focused = getCurrentFocus();
            boolean inSidebar = focused != null && focused.getParent() == followedList;
            if (code == KeyEvent.KEYCODE_DPAD_LEFT && shelf != null && shelf.hasFocus() && shelf.focusCol() == 0) {
                View target = sidebarFocusTarget();
                if (target != null) {
                    target.requestFocus();
                    return true;
                }
            } else if (inSidebar && code == KeyEvent.KEYCODE_DPAD_RIGHT) {
                lastSidebarFocus = focused;
                if (shelf != null && !shelf.isEmpty()) shelf.requestFocus();
                return true;
            } else if (inSidebar && code == KeyEvent.KEYCODE_DPAD_UP && focused == firstSidebarRow()) {
                lastSidebarFocus = focused;
                View nav = navItems.isEmpty() ? searchItem : navItems.get(0);
                if (nav != null) nav.requestFocus();
                return true;
            }
            if (inSidebar) lastSidebarFocus = focused;
        }
        if (code == KeyEvent.KEYCODE_BACK) {
            if (ev.getAction() == KeyEvent.ACTION_UP) back();
            return true;
        }
        return super.dispatchKeyEvent(ev);
    }

    private void back() {
        if (!stack.isEmpty()) {
            PageState ps = stack.remove(stack.size() - 1);
            browse.invalidate();
            navTitle = ps.title;
            crumb.setText(crumbLine(ps.title));
            if (stack.isEmpty() && selectedNav < 0) searchBox.setVisibility(View.VISIBLE); // back to the results
            show(ps.page, null, ps.row, ps.col);
            // back from a title page opened from the first section: what was just watched is on top
            if (stack.isEmpty()) refreshContinue();
            shelf.requestFocus();
            return;
        }
        if (shelf.hasFocus() || searchBox.hasFocus()) {
            (selectedNav >= 0 ? navItems.get(selectedNav) : searchItem).requestFocus();
            return;
        }
        finish();
    }

    /** Opens a tile in its service: Pluto TV tunes the channel, the others open their screen on the tile. */
    /** Opens {@code it}'s "More like this" grid in its service's screen (from the player). */
    public static void openSimilar(android.app.Activity a, String service, Item it) {
        Intent i = new Intent(a, ServiceActivity.class);
        i.putExtra(EXTRA_SERVICE, service);
        i.putExtra(EXTRA_ITEM, Library.encode(it));
        i.putExtra(EXTRA_SIMILAR, true);
        a.startActivity(i);
    }

    /** The service's own similar titles for the tile, as a page pushed on this screen (BACK returns). */
    private void showSimilar(final Item it) {
        final int[] gen = {0};
        load("More like this", new Loader() {
            @Override
            public Item.Page run() throws IOException {
                return source.similar(it, new Source.Progress() {
                    @Override
                    public void partial(final Item.Page p) {
                        // the first rows while the rest is gathered; the complete page replaces them keeping focus
                        main.post(new Runnable() {
                            @Override
                            public void run() {
                                if (!browse.noteShown(gen[0]) || isFinishing() || current != null || p.isEmpty()) return;
                                show(p, null, 0, 0);
                            }
                        });
                    }
                });
            }
        }, true, BrowseLoad.Kind.PARTIAL);
        gen[0] = browse.generation();
    }

    public static void openInService(android.app.Activity a, String service, Item it) {
        Intent i;
        if (service.equals("pluto")) {
            i = new Intent(a, com.goomero.cleartv.pluto.PlutoActivity.class);
            if (it != null) i.putExtra(com.goomero.cleartv.pluto.PlutoActivity.EXTRA_CHANNEL, it.id);
        } else {
            i = new Intent(a, ServiceActivity.class);
            i.putExtra(EXTRA_SERVICE, service);
            if (it != null) {
                Item copy = new Item(it.kind, it.id, it.title, it.subtitle, it.image, it.badge, it.extra);
                copy.description = it.description;
                i.putExtra(EXTRA_ITEM, Library.encode(copy));
            }
        }
        a.startActivity(i);
    }

    /** This screen's source when it is {@code service}'s, else null (GoToChannel reuses it). */
    Source sourceFor(String service) {
        return source != null && source.id().equals(service) ? source : null;
    }

    /** OK held (or MENU) on a tile: Play, Go to channel, Favorites (live stations), the Home watchlist and Continue watching. */
    @Override
    public void onLongClickItem(final Item it) {
        showTileMenu(it, 0);
    }

    /** The tile whose menu is open (a menu rebuilt when its service answers later). */
    private Item menuItem;

    private void showTileMenu(final Item it, int focus) {
        final String svc = it.service != null ? it.service : source.id();
        if (svc.equals("all")) return;
        final java.util.List<String> rows = new java.util.ArrayList<>();
        final java.util.List<Runnable> acts = new java.util.ArrayList<>();
        rows.add(it.kind == Item.LIVE ? "Watch now" : "Play / open");
        acts.add(new Runnable() { public void run() { onClickItem(it); } });
        // the tile's channel, creator, series or show page (hidden where the service has none for it)
        String ch = GoToChannel.label(this, svc, it);
        if (ch != null) {
            rows.add(ch);
            acts.add(new Runnable() { public void run() {
                GoToChannel.open(ServiceActivity.this, svc, it, svc.equals(source.id()) ? new GoToChannel.Opener() {
                    @Override
                    public void openHere(Item page) {
                        onClickItem(page);
                    }
                } : null);
            } });
        }
        // the service's own similar titles (YouTube related videos, Tubi's You May Also Like, Prime's also-watched rows)
        if (svc.equals(source.id()) && source.hasSimilar(it)) {
            rows.add("More like this");
            acts.add(new Runnable() { public void run() { showSimilar(it); } });
        }
        // the service's own "don't recommend this channel" (YouTube, signed in, when the tile's menu offers it);
        // otherwise ClearTV's own "Hide channel" for a tile whose channel is known
        final Source hs = sourceOrNew(svc);
        final String hideLabel = hs == null ? null : hs.hideLabel(it);
        final String[] key = hs == null ? null : hs.channelKey(it);
        if (hideLabel != null) {
            rows.add(hideLabel);
            acts.add(new Runnable() { public void run() { hideChannel(svc, hs, it); } });
        } else if (key != null) {
            rows.add("Hide channel");
            acts.add(new Runnable() { public void run() { markHidden(svc, hs, it, null, false); } });
        }
        if (hideLabel == null && hs != null && it.hideMenu != null) {
            // the service sends the tile's menu only on request: ask now and add the entry when it answers
            io.execute(new Runnable() {
                @Override
                public void run() {
                    boolean found = false;
                    try {
                        found = hs.resolveHide(it);
                    } catch (IOException e) {
                        Log.w(TAG, svc + " tile menu: " + e.getMessage());
                    }
                    if (!found) return;
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            if (isFinishing() || menuItem != it || !panel.isShowing()) return;
                            showTileMenu(it, Math.max(0, panel.focusedRow()));
                        }
                    });
                }
            });
        }
        if (it.kind == Item.LIVE) {
            final boolean fav = LiveLists.isFavorite(this, svc, it.id);
            rows.add(fav ? "Remove from Favorites" : "★ Add to Favorites");
            acts.add(new Runnable() { public void run() {
                boolean now = LiveLists.toggleFavorite(ServiceActivity.this, svc, it);
                Toast.makeText(ServiceActivity.this, (now ? "★ Added to Favorites: " : "Removed from Favorites: ") + it.title, Toast.LENGTH_SHORT).show();
                if (svc.equals(source.id())) reload();
            } });
        }
        final boolean pinned = Library.isFavorite(this, svc, it.id);
        if (it.kind == Item.LIVE) rows.add(pinned ? "Remove from Home watchlist" : "Pin to Home watchlist");
        else rows.add(pinned ? "Remove from Favorites (Home watchlist)" : "★ Add to Favorites (Home watchlist)");
        acts.add(new Runnable() { public void run() {
            boolean now = Library.toggleFavorite(ServiceActivity.this, svc, it);
            Toast.makeText(ServiceActivity.this, now ? "★ Added to Favorites on Home: " + it.title : "Removed from Home: " + it.title, Toast.LENGTH_SHORT).show();
        } });
        if (Library.resumeAt(this, svc, it.id) > 0) {
            rows.add("Remove from Continue watching");
            acts.add(new Runnable() { public void run() {
                Library.forget(ServiceActivity.this, svc, it.id);
                Toast.makeText(ServiceActivity.this, "Removed from Continue watching", Toast.LENGTH_SHORT).show();
            } });
        }
        rows.add("Cancel");
        acts.add(null);
        menuItem = it;
        panel.show(it.title, rows.toArray(new String[0]), new Panel.OnPick() {
            @Override
            public void onPick(int which) {
                Runnable r = acts.get(which);
                if (r != null) r.run();
            }
        }, focus);
    }

    /** This screen's source for {@code svc}, or a new one for a tile of another service (all-services search). */
    private Source sourceOrNew(String svc) {
        if (svc.equals(source.id())) return source;
        if (!svc.equals("youtube") && !svc.equals("tubi") && !svc.equals("prime") && !svc.equals("paramount") && !svc.equals("twitch")) return null;
        return Source.create(this, svc);
    }

    /**
     * Sends the service's "don't recommend this channel" for a tile, then takes that channel's tiles off the rows at
     * once with a confirmation; Undo (when the service gives an undo token) takes it back and puts the tiles back.
     */
    private void hideChannel(final String svc, final Source hs, final Item it) {
        if (it.hideUndo != null) {
            sendHide(svc, hs, it);
            return;
        }
        // nothing to take it back with up front: confirm first, as the service's own app does
        menuItem = null;
        panel.show(hs.hideLabel(it) + ": " + channelName(it) + "?", new String[]{"Confirm", "Go back"}, new Panel.OnPick() {
            @Override
            public void onPick(int which) {
                if (which == 0) sendHide(svc, hs, it);
            }
        });
    }

    private static String channelName(Item it) {
        return it.channel != null && !it.channel.title.isEmpty() && !it.channel.title.equals("Channel")
                ? it.channel.title : "this channel";
    }

    private void sendHide(final String svc, final Source hs, final Item it) {
        io.execute(new Runnable() {
            @Override
            public void run() {
                String undo = null, err = null;
                try {
                    undo = hs.hide(it);
                } catch (IOException e) {
                    Log.w(TAG, svc + " hide channel: " + e.getMessage());
                    err = message(e);
                }
                final String undoToken = undo, error = err;
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        if (isFinishing()) return;
                        if (error != null) {
                            Toast.makeText(ServiceActivity.this, error, Toast.LENGTH_LONG).show();
                            return;
                        }
                        markHidden(svc, hs, it, undoToken, true);
                    }
                });
            }
        });
    }

    /**
     * Puts the tile's channel on ClearTV's hidden list and takes its tiles off the rows at once, with a confirmation:
     * after the service's own feedback ({@code sent}) its undo token when it gave one, else (ClearTV's own hide) Undo.
     */
    private void markHidden(final String svc, final Source hs, final Item it, final String undoToken, final boolean sent) {
        final String[] key = hs.channelKey(it);
        final String name = key != null && !key[1].isEmpty() ? key[1] : channelName(it);
        if (key != null) HiddenChannels.add(this, svc, key);
        final Runnable restore = dropHiddenOnScreen();
        hiddenStamp = HiddenChannels.stamp(this);
        Log.i(TAG, svc + " hidden channel " + name + (key == null ? " (not kept: no channel on the tile)" : "")
                + (sent ? ", sent to " + hs.name() : ", ClearTV only"));
        String msg = sent ? "You won't see " + name + " recommended" : "Hidden: " + name;
        if (sent && undoToken == null) {
            Toast.makeText(this, msg + ". Settings > Hidden channels shows it again in ClearTV.", Toast.LENGTH_LONG).show();
            return;
        }
        menuItem = null;
        panel.show(msg, new String[]{"OK", "Undo"}, new Panel.OnPick() {
            @Override
            public void onPick(int which) {
                if (which == 1) undoHide(svc, hs, key, undoToken, restore);
            }
        });
    }

    /** Takes a hide back: the service's undo first (when there is one), then ClearTV's list, and the tiles return. */
    private void undoHide(final String svc, final Source hs, final String[] key, final String undoToken, final Runnable restore) {
        io.execute(new Runnable() {
            @Override
            public void run() {
                String err = null;
                try {
                    if (undoToken != null) hs.undoHide(undoToken);
                } catch (IOException e) {
                    Log.w(TAG, svc + " undo hide channel: " + e.getMessage());
                    err = message(e);
                }
                final String error = err;
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        if (isFinishing()) return;
                        if (error != null) {
                            Toast.makeText(ServiceActivity.this, error, Toast.LENGTH_LONG).show();
                            return;
                        }
                        if (key != null) HiddenChannels.remove(ServiceActivity.this, svc, key);
                        hiddenStamp = HiddenChannels.stamp(ServiceActivity.this);
                        if (restore != null) restore.run();
                        Toast.makeText(ServiceActivity.this, "Undone: the channel shows again", Toast.LENGTH_SHORT).show();
                    }
                });
            }
        });
    }

    /** The hidden list changed while this screen was away (another screen, Settings): apply it to the rows. */
    private void applyHiddenChanges() {
        String now = HiddenChannels.stamp(this), was = hiddenStamp;
        if (now.equals(was)) return;
        hiddenStamp = now;
        // only additions (the list grows at its end): drop tiles in place; a channel shown again needs fresh rows
        if (now.startsWith(was.substring(0, was.length() - 1))) dropHiddenOnScreen();
        else reload();
    }

    private Source keySource(String svc) {
        if (svc.equals(source.id())) return source;
        Source k = keySources.get(svc);
        if (k == null && !keySources.containsKey(svc)) {
            k = sourceOrNew(svc);
            keySources.put(svc, k);
        }
        return k;
    }

    private boolean isHidden(Item x, List<HiddenChannels.Entry> hid) {
        if (hid.isEmpty()) return false;
        String svc = x.service != null ? x.service : source.id();
        Source k = keySource(svc);
        return k != null && HiddenChannels.contains(hid, svc, k.channelKey(x));
    }

    /** Takes hidden channels' tiles off a page's rows; a row they emptied goes too. True when anything was taken. */
    private boolean dropHidden(Item.Page p) {
        if (p == null) return false;
        List<HiddenChannels.Entry> hid = HiddenChannels.all(this);
        if (hid.isEmpty()) return false;
        Item.Shelf gridShelf = p.grid >= 0 && p.grid < p.shelves.size() ? p.shelves.get(p.grid) : null;
        boolean any = false;
        for (int r = p.shelves.size() - 1; r >= 0; r--) {
            Item.Shelf s = p.shelves.get(r);
            int before = s.items.size();
            for (int i = s.items.size() - 1; i >= 0; i--) if (isHidden(s.items.get(i), hid)) s.items.remove(i);
            if (s.items.size() == before) continue;
            any = true;
            if (s.items.isEmpty() && s.more == null) p.shelves.remove(r);
        }
        if (any) p.grid = gridShelf == null ? -1 : p.shelves.indexOf(gridShelf);
        return any;
    }

    /** dropHidden on the page on screen, keeping focus near where it was; returns what puts the tiles back. */
    private Runnable dropHiddenOnScreen() {
        final Item.Page p = current;
        if (p == null) return null;
        final int fr = shelf.focusRow(), fc = shelf.focusCol(), grid = p.grid;
        final List<Item.Shelf> shelves = new ArrayList<>(p.shelves);
        final List<List<Item>> items = new ArrayList<>();
        for (Item.Shelf s : shelves) items.add(new ArrayList<>(s.items));
        if (!dropHidden(p)) return null;
        Item.Shelf fs = fr < shelves.size() ? shelves.get(fr) : null;
        int nr = fs == null ? -1 : p.shelves.indexOf(fs), nc = 0;
        if (nr < 0) {
            nr = Math.min(fr, p.shelves.size() - 1);
        } else {
            // the same place in the row, less the tiles taken before it
            List<Item> was = items.get(fr);
            for (int i = 0; i < fc && i < was.size(); i++) if (fs.items.contains(was.get(i))) nc++;
            nc = Math.min(nc, fs.items.size() - 1);
        }
        shelf.setPage(p, Math.max(0, nr), Math.max(0, nc));
        if (p.isEmpty()) showStatus(p.empty.isEmpty() ? "Nothing here yet." : p.empty);
        return new Runnable() {
            @Override
            public void run() {
                if (current != p) return;
                p.shelves.clear();
                p.shelves.addAll(shelves);
                for (int i = 0; i < shelves.size(); i++) {
                    shelves.get(i).items.clear();
                    shelves.get(i).items.addAll(items.get(i));
                }
                p.grid = grid;
                status.setVisibility(View.GONE);
                shelf.setPage(p, fr, fc);
            }
        };
    }

    private void showMenu() {
        String acct = source.signedIn() ? "Sign out of " + source.name() : "Sign in to " + source.name();
        menuItem = null;
        panel.show(source.name(), new String[]{"Reload", acct, "ClearTV home"}, new Panel.OnPick() {
            @Override
            public void onPick(int which) {
                if (which == 0) reload();
                else if (which == 1) {
                    if (source.signedIn()) signOut();
                    else account();
                } else finish();
            }
        });
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (level >= TRIM_MEMORY_UI_HIDDEN) {
            images.trim();
            heroImages.trim();
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (preview != null) {
            preview.stop();
            previewBox.setVisibility(View.GONE);
        }
    }

    @Override
    protected void onDestroy() {
        main.removeCallbacksAndMessages(null);
        if (codeCard != null) ((SignInCard) codeCard).close();
        if (profileCard != null) profileCard.close();
        io.shutdownNow();
        avatarIo.shutdownNow();
        images.shutdown();
        heroImages.shutdown();
        if (preview != null) preview.release();
        super.onDestroy();
    }
}
