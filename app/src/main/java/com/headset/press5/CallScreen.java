package com.headset.press5;

import android.app.ActivityManager;
import android.content.ComponentName;
import android.content.Context;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * מעלה את מסך השיחה לחזית (מסך הבית / אפליקציה אחרת) ומוודא לפי חלון הפוקוס.
 * הרעיון נלקח מ-CallScreen באפליקציית "שליחת תווים מהטלפון". חוסם - להריץ בת'רד רקע.
 * הכול דרך RootSession (סשן su אחד), כדי שלא תקפוץ הודעת Magisk נוספת.
 */
final class CallScreen {
    private CallScreen() {}

    private static final long SWITCH_WAIT_MS = 1200L;
    private static final long CMD_TIMEOUT_MS = 12000L;
    private static final Pattern COMPONENT = Pattern.compile("([A-Za-z0-9_.]+/[A-Za-z0-9_.$]+)");

    private static final String[] FALLBACK_CMDS = {
            "am start -n com.android.phone/.InCallScreen",
            "am start -a android.intent.action.MAIN -n com.android.incallui/.InCallActivity",
            "am start -n com.google.android.dialer/com.android.incallui.InCallActivity",
            "am start -n com.android.dialer/com.android.incallui.InCallActivity"
    };

    /** מה נוסה ומה היה בחזית (לאבחון, נכתב ליומן). */
    static volatile String lastInfo = "";

    /** החלון שבפוקוס, למשל "com.android.phone/com.android.phone.InCallScreen" (או ריק). */
    static String focusedWindow() {
        String out = RootSession.run("dumpsys window windows | grep mCurrentFocus", CMD_TIMEOUT_MS);
        if (out == null) return "";
        int i = out.indexOf("mCurrentFocus");
        if (i < 0) return "";
        String line = out.substring(i);
        int nl = line.indexOf('\n');
        if (nl >= 0) line = line.substring(0, nl);
        int sp = line.lastIndexOf(' ');
        String w = sp >= 0 ? line.substring(sp + 1) : line;
        return w.replace("}", "").trim();
    }

    static boolean isCallUi(String w) {
        String l = w.toLowerCase();
        if (l.contains("headset.press5")) return false;
        if (l.contains("dialtacts") || l.contains("dialpad") || l.contains("contacts")) return false;
        return l.contains("phone") || l.contains("dialer") || l.contains("incall")
                || l.contains("telecom") || l.contains("call");
    }

    private static boolean isCallComponent(ComponentName c) {
        if (c == null) return false;
        String s = c.flattenToString().toLowerCase();
        if (s.contains("headset.press5") || s.contains("dialtacts")) return false;
        return s.contains("incall") || s.contains("com.android.phone")
                || s.contains("dialer") || s.contains("telecom");
    }

    /** מעביר לחזית את משימת מסך השיחה (בלי intent שמסך השיחה עלול להקריס). */
    @SuppressWarnings("deprecation")
    private static boolean moveCallTaskToFront(Context ctx) {
        try {
            ActivityManager am = (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
            ActivityManager.RunningTaskInfo best = null;
            for (ActivityManager.RunningTaskInfo t : am.getRunningTasks(50)) {
                if (isCallComponent(t.topActivity) || isCallComponent(t.baseActivity)) {
                    boolean topIn = t.topActivity != null
                            && t.topActivity.flattenToString().toLowerCase().contains("incall");
                    if (best == null || topIn) best = t;
                    if (topIn) break;
                }
            }
            if (best == null) return false;
            am.moveTaskToFront(best.id, 0);
            return true;
        } catch (Throwable e) {
            return false;
        }
    }

    /** אקטיביטי של מסך שיחה שהמערכת כבר מכירה. */
    private static List<String> discoverCommands() {
        List<String> cmds = new ArrayList<String>();
        String out = RootSession.run(
                "dumpsys activity activities | grep -i -E 'incall|InCallScreen|calling'", CMD_TIMEOUT_MS);
        if (out == null) return cmds;
        for (String line : out.split("\n")) {
            Matcher m = COMPONENT.matcher(line);
            while (m.find()) {
                String comp = m.group(1);
                String l = comp.toLowerCase();
                if (l.contains("headset.press5")) continue;
                if (!(l.contains("incall") || l.contains("call"))) continue;
                if (l.contains("dialtacts") || l.contains("dialpad")) continue;
                String c = "am start -n " + comp;
                if (!cmds.contains(c)) cmds.add(c);
            }
        }
        return cmds;
    }

    /** true = מסך השיחה בחזית (אחרי ניסיון להעלות אותו). */
    static boolean bringToFront(Context ctx) {
        try {
            String w = focusedWindow();
            lastInfo = "התחלה: " + w;
            if (isCallUi(w)) return true;
            if (moveCallTaskToFront(ctx)) {
                Thread.sleep(SWITCH_WAIT_MS);
                String mw = focusedWindow();
                lastInfo += " | moveTaskToFront => " + mw;
                if (isCallUi(mw)) return true;
            }
            List<String> cmds = discoverCommands();
            for (String c : FALLBACK_CMDS) if (!cmds.contains(c)) cmds.add(c);
            for (String c : cmds) {
                RootSession.run(c, CMD_TIMEOUT_MS);
                Thread.sleep(SWITCH_WAIT_MS);
                String fw = focusedWindow();
                lastInfo += " | " + c.replace("am start -n ", "") + " => " + fw;
                if (isCallUi(fw)) return true;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return false;
    }
}
