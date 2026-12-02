package com.gushu.longvc.proxy;

import android.content.res.Configuration;
import android.icu.util.ULocale;
import android.os.LocaleList;

import java.util.LinkedHashSet;
import java.util.Locale;

/** Invoked by the root controller with a verified, read-only DEX. */
public final class RegionLocale {
    public static void main(String[] args) throws Exception {
        if (args.length == 2 && "resolve".equals(args[0])) {
            if (!args[1].matches("[A-Z]{2}")) throw new IllegalArgumentException("Country code");
            ULocale locale = ULocale.addLikelySubtags(ULocale.forLanguageTag("und-" + args[1]));
            if (!args[1].equals(locale.getCountry()) || "und".equals(locale.getLanguage())
                    || locale.getLanguage().isEmpty()) throw new IllegalArgumentException("Unknown region");
            String tags = new Locale.Builder().setLanguage(locale.getLanguage())
                    .setRegion(args[1]).build().toLanguageTag();
            if ("zh".equals(locale.getLanguage())) tags = locale.toLanguageTag();
            System.out.println(tags);
            return;
        }

        Class<?> api = Class.forName("android.app.IActivityManager");
        Object service = Class.forName("android.app.ActivityManager").getMethod("getService").invoke(null);
        var getConfiguration = api.getMethod("getConfiguration");
        LocaleList current = ((Configuration) getConfiguration.invoke(service)).getLocales();
        if (args.length == 1 && "get".equals(args[0])) {
            System.out.println(current.toLanguageTags());
            return;
        }
        if (args.length != 2 || !"restore".equals(args[0])
                || !args[1].matches("[A-Za-z0-9-]+(,[A-Za-z0-9-]+)*") || args[1].length() > 4096) {
            throw new IllegalArgumentException("Invalid locale arguments");
        }
        LinkedHashSet<String> tags = new LinkedHashSet<>();
        for (String value : args[1].split(",")) tags.add(new Locale.Builder().setLanguageTag(value).build().toLanguageTag());
        LocaleList requested = LocaleList.forLanguageTags(String.join(",", tags));
        if (!requested.equals(current)) {
            Configuration updated = new Configuration();
            updated.setLocales(requested);
            Configuration.class.getField("userSetLocale").setBoolean(updated, true);
            try {
                api.getMethod("updatePersistentConfigurationWithAttribution",
                        Configuration.class, String.class, String.class)
                        .invoke(service, updated, "com.android.shell", null);
            } catch (NoSuchMethodException olderAndroid) {
                api.getMethod("updatePersistentConfiguration", Configuration.class).invoke(service, updated);
            }
        }
        if (!requested.equals(((Configuration) getConfiguration.invoke(service)).getLocales())) {
            throw new IllegalStateException("System did not accept the locale list");
        }
        System.out.println(requested.toLanguageTags());
    }
}
