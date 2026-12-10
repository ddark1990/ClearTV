package com.goomero.cleartv.state;

/**
 * Service screen: section, search or a title, plus the load that is allowed to draw. A late answer for an older
 * generation is dropped. A failed cache refresh keeps the cache; a failed "more like this" does not look finished.
 */
public final class BrowseLoad {
    public enum Screen { SECTION, SEARCH, DETAIL }

    public enum Kind { FRESH, CACHE, PARTIAL }

    public enum Arrival { DROP, SHOW, REPLACE, KEEP, FAIL }

    public enum Row { DROP, RETRY, END, MORE }

    private Screen screen = Screen.SECTION;
    private int generation;
    private Kind kind = Kind.FRESH;
    private boolean showed;
    private boolean loadingMore;
    private int pageGen;
    private String pageToken;

    public Screen screen() {
        return screen;
    }

    public int generation() {
        return generation;
    }

    public boolean loadingMore() {
        return loadingMore;
    }

    public void section() {
        screen = Screen.SECTION;
    }

    public void search() {
        screen = Screen.SEARCH;
    }

    public void detail() {
        screen = Screen.DETAIL;
    }

    /** Back from a title to the search or the section that opened it. */
    public void closeDetail(boolean searchUnderneath) {
        screen = searchUnderneath ? Screen.SEARCH : Screen.SECTION;
    }

    public int begin(Kind k) {
        generation++;
        kind = k;
        showed = false;
        loadingMore = false;
        pageGen = 0;
        pageToken = null;
        return generation;
    }

    /** Drops in-flight answers (BACK to a page already on the stack) without starting a fetch. */
    public int invalidate() {
        generation++;
        showed = false;
        loadingMore = false;
        pageGen = 0;
        pageToken = null;
        return generation;
    }

    /** The cached section or the first similar rows are on screen. */
    public boolean noteShown(int gen) {
        if (gen != generation) return false;
        if (kind != Kind.CACHE && kind != Kind.PARTIAL) return false;
        showed = true;
        return true;
    }

    public Arrival arrive(int gen, boolean ok) {
        if (gen != generation) return Arrival.DROP;
        Kind k = kind;
        boolean had = showed;
        kind = Kind.FRESH;
        showed = false;
        if (!ok && had && k == Kind.CACHE) return Arrival.KEEP;
        if (!ok && had && k == Kind.PARTIAL) return Arrival.FAIL;
        if (ok && had) return Arrival.REPLACE;
        return Arrival.SHOW;
    }

    public boolean startPaging(String token) {
        if (loadingMore || token == null) return false;
        loadingMore = true;
        pageGen = generation;
        pageToken = token;
        return true;
    }

    /**
     * @return false when {@code gen} is not the paging request still in flight. The flag is left alone so a
     * newer page's fetch is not cleared by the old one.
     */
    public boolean finishPaging(int gen) {
        if (gen == 0 || gen != pageGen) return false;
        loadingMore = false;
        pageGen = 0;
        return true;
    }

    public String pagingToken() {
        return pageToken;
    }

    public Row finishRow(int gen, boolean ioError, boolean empty) {
        if (gen != generation) return Row.DROP;
        if (ioError) return Row.RETRY;
        if (empty) return Row.END;
        return Row.MORE;
    }
}
