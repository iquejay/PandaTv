package com.github.catvod.crawler;

import android.content.Context;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Compile-time stub of the CatVod TVBox spider host class.
 *
 * <p>At runtime the plugin is loaded with {@code DexClassLoader} whose parent is the app's
 * ClassLoader, which already provides the real {@code com.github.catvod.crawler.Spider}
 * (same signatures). Parent-first class loading means this copy is never used.</p>
 */
public abstract class Spider {
    public String siteKey;

    public void init(Context context) throws Exception {
    }

    public void init(Context context, String extend) throws Exception {
        init(context);
    }

    public String homeContent(boolean filter) throws Exception {
        return "";
    }

    public String categoryContent(String tid, String pg, boolean filter, HashMap<String, String> extend) throws Exception {
        return "";
    }

    public String detailContent(List<String> ids) throws Exception {
        return "";
    }

    public String searchContent(String key, boolean quick) throws Exception {
        return "";
    }

    public String playerContent(String flag, String id, List<String> vipFlags) throws Exception {
        return "";
    }

    public String action(String action) throws Exception {
        return "";
    }

    public Object[] proxyLocal(Map<String, String> params) throws Exception {
        return null;
    }

    public void destroy() {
    }
}
