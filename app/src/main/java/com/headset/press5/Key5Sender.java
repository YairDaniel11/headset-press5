package com.headset.press5;

import android.content.Context;
import android.media.AudioManager;
import android.media.ToneGenerator;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * מבצע את הקשת 5 בפועל. שתי שיטות:
 * - נגישות: KeypadClickService לוחץ על מקש 5 במסך השיחה (בלי רוט).
 * - רוט: קריאת su אחת שמבצעת את הכול:
 *     1. "service call phone 4 i32 1" = ITelephony.showCallScreenWithDialpad(true)
 *        (טרנזקציה 4 ב-4.4): אותה פעולה שהמערכת עצמה עושה בלחיצה על התראת
 *        השיחה - מעלה את מסך השיחה לחזית עם לוח המקשים פתוח. ב-4.4 מסך השיחה
 *        מקבל מקשי ספרה רק כשלוח המקשים שלו גלוי. (am start ישיר למסך השיחה
 *        הקריס את המחייגן ב-ROM הזה, ולכן לא משתמשים בו.)
 *     2. "input keyevent 12" = KEYCODE_5 לחלון שבפוקוס (מסך השיחה).
 *   קריאה אחת בלבד ולא כמה: כל קריאת su מקפיצה הודעת Magisk "הוענקו הרשאות".
 * במצב אוטומטי: נגישות אם מחוברת, אחרת רוט.
 */
final class Key5Sender {
    private Key5Sender() {}

    private static final int KEYCODE_5 = 12;
    private static final long ROOT_TIMEOUT_MS = 8000L;
    private static final long SCREEN_WAKE_MS = 8000L;
    /** המתנה אחרי הערת מסך, לפני הלחיצה (מסך השיחה צריך לעלות). */
    private static final long WAKE_SETTLE_MS = 1200L;

    /** מונע שתי הקשות במקביל (הקשה חוזרת בזמן שהקודמת עדיין רצה). */
    private static final AtomicBoolean BUSY = new AtomicBoolean(false);

    /** נקרא בסוף השיחה: סוגר את סשן ה-su. */
    static void closeRoot() {
        new Thread(new Runnable() {
            @Override
            public void run() {
                RootSession.close();
            }
        }, "press5-root-close").start();
    }

    /** בדיקה ידנית: מקש 5. */
    static void send(final Context c) {
        send(c, KEYCODE_5);
    }

    /** מקיש את keyCode (ספרה, * או #) בשיחה. */
    static void send(final Context c, final int keyCode) {
        final String method = AppPrefs.getMethod(c);
        final boolean useAccessibility = !AppPrefs.METHOD_ROOT.equals(method);
        final boolean useRoot = !AppPrefs.METHOD_ACCESSIBILITY.equals(method);

        if (useAccessibility && KeypadClickService.isConnected()) {
            // מסך כבוי: מעירים, וממתינים שמסך השיחה יעלה - אחרת אין חלון פעיל וההקשה אובדת.
            final boolean woke = wakeScreen(c);
            final String ch = keyChar(keyCode);
            if (woke) {
                new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        KeypadClickService.requestPress(ch);
                    }
                }, WAKE_SETTLE_MS);
            } else {
                KeypadClickService.requestPress(ch);
            }
            return;
        }
        if (!useRoot) {
            DiagnosticsLog.add(c, "שירות הנגישות לא מחובר - שולח צליל DTMF (ניסיוני)");
            playTone(c, keyCode);
            return;
        }
        if (!BUSY.compareAndSet(false, true)) {
            DiagnosticsLog.add(c, "רוט: הקשה קודמת עדיין רצה - מדלג");
            return;
        }
        // su חוסם - חייב thread רקע (ראו RootShell).
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    sendViaRoot(c, keyCode);
                } finally {
                    BUSY.set(false);
                }
            }
        }, "press5-root").start();
    }

    /** התו של המקש, לחיפוש בשירות הנגישות. */
    private static String keyChar(int keyCode) {
        return AppPrefs.keyLabel(keyCode);
    }

    private static void sendViaRoot(Context c, int keyCode) {
        if (wakeScreen(c)) {
            try { Thread.sleep(WAKE_SETTLE_MS); } catch (InterruptedException ignored) { }
        }
        // קודם מעלים את מסך השיחה לחזית (ממסך הבית / אפליקציה אחרת) ומוודאים לפי חלון הפוקוס.
        boolean front = CallScreen.bringToFront(c);
        DiagnosticsLog.add(c, "רוט: מסך שיחה בחזית=" + front + " (" + CallScreen.lastInfo + ")");
        // 2>&1: שגיאות נכנסות לפלט, כדי שאפשר יהיה לראות אותן ביומן.
        // ההזרקה: Key5Injector (app_process, IInputManager) במקום "input keyevent" - מהיר, והמקש
        // הראשון נלחץ 400 מ"ש. אם ההזרקה נכשלת (פלט שאינו OK) חוזרים ל-input keyevent.
        String cmd = "service call phone 4 i32 1 2>&1; sleep 1; "
                + "R=$(CLASSPATH='" + c.getPackageCodePath() + "' app_process /system/bin "
                + "com.headset.press5.Key5Injector " + keyCode + " 400 2>&1); echo \"inject: $R\"; "
                + "case \"$R\" in OK*) ;; *) input keyevent " + keyCode + " 2>&1;; esac";
        // סשן אחד לכל השיחה (ראו RootSession) - כדי שההודעה של Magisk לא תקפוץ בכל הקשה.
        // הפעם הראשונה כוללת את אישור ה-su, ולכן תקרת הזמן שלה ארוכה יותר.
        String out = RootSession.run(cmd, ROOT_TIMEOUT_MS + 4000L);
        if (out == null) {
            DiagnosticsLog.add(c, "רוט: su לא הגיב בזמן");
            return;
        }
        String shown = out.trim().replace(String.valueOf((char) 10), " | ");
        if (shown.length() > 120) shown = shown.substring(0, 120);
        DiagnosticsLog.add(c, "רוט: נשלח מסך שיחה + מקש " + AppPrefs.keyLabel(keyCode) + ". פלט: " + shown);
    }

    /**
     * מדליק את המסך לכמה שניות - אחרת (טלפון בכיס) הקשה לא מגיעה לחלון.
     * מחזיר true אם המסך היה כבוי והופעל כעת (צריך להמתין לפני ההקשה).
     */
    @SuppressWarnings("deprecation")
    private static boolean wakeScreen(Context c) {
        try {
            PowerManager pm = (PowerManager) c.getSystemService(Context.POWER_SERVICE);
            if (pm == null) return false;
            boolean on = android.os.Build.VERSION.SDK_INT >= 20 ? pm.isInteractive() : pm.isScreenOn();
            PowerManager.WakeLock wl = pm.newWakeLock(PowerManager.FULL_WAKE_LOCK
                    | PowerManager.ACQUIRE_CAUSES_WAKEUP, "Press5::Screen");
            wl.acquire(SCREEN_WAKE_MS);
            return !on;
        } catch (Exception ignored) {
            return false;
        }
    }

    /**
     * גיבוי בלי רוט ובלי נגישות: צליל DTMF אמיתי (כמו חיוג צלילי) דרך הרמקול.
     * ניסיוני - תלוי במכשיר ובביטול הד; עובד גם כשהמסך כבוי.
     */
    private static void playTone(final Context c, final int keyCode) {
        final int tone;
        if (keyCode >= android.view.KeyEvent.KEYCODE_0 && keyCode <= android.view.KeyEvent.KEYCODE_9) {
            tone = keyCode - android.view.KeyEvent.KEYCODE_0;
        } else if (keyCode == android.view.KeyEvent.KEYCODE_POUND) {
            tone = ToneGenerator.TONE_DTMF_P;
        } else if (keyCode == android.view.KeyEvent.KEYCODE_STAR) {
            tone = ToneGenerator.TONE_DTMF_S;
        } else {
            return;
        }
        new Thread(new Runnable() {
            @Override
            public void run() {
                AudioManager am = (AudioManager) c.getSystemService(Context.AUDIO_SERVICE);
                boolean wasSpeaker = am != null && am.isSpeakerphoneOn();
                ToneGenerator tg = null;
                try {
                    if (am != null) am.setSpeakerphoneOn(true);
                    tg = new ToneGenerator(AudioManager.STREAM_DTMF, 100);
                    tg.startTone(tone, 200);
                    Thread.sleep(300);
                } catch (Exception ignored) {
                } finally {
                    if (tg != null) tg.release();
                    if (am != null) am.setSpeakerphoneOn(wasSpeaker);
                }
            }
        }, "press5-tone").start();
    }
}
