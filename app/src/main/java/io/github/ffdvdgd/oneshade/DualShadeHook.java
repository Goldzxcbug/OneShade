package io.github.ffdvdgd.oneshade;

import android.content.res.Configuration;
import android.graphics.Rect;
import android.os.Build;
import android.util.Log;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;

/** Uses the real Oplus notification and QS controllers, without copying notifications. */
public final class DualShadeHook extends XposedModule {
    private static final String TAG = "OPD2413DualShade";
    private static final String PAGER = "com.oplus.systemui.separate.OplusPanelViewPagerController";
    private static final Map<Class<?>, Map<String, Field>> FIELDS = new HashMap<>();
    private static final Map<Class<?>, Map<String, Method>> METHODS = new HashMap<>();
    private final List<XposedInterface.HookHandle> hooks = new ArrayList<>();
    private DualShade shade;

    @Override
    public void onPackageReady(PackageReadyParam param) {
        if (!"com.android.systemui".equals(param.getPackageName())
                || !"OPD2413".equals(Build.MODEL)) {
            return;
        }
        try {
            ClassLoader loader = param.getClassLoader();
            Class<?> pager = Class.forName(PAGER, false, loader);
            Class<?> notification = Class.forName(
                    "com.android.systemui.shade.NotificationPanelViewController", false, loader);
            Class<?> qs = Class.forName(
                    "com.oplus.systemui.separate.OplusSeparateQSManager", false, loader);
            hookAllMethods(pager, "onInit", chain -> {
                Object result = chain.proceed();
                try {
                    View view = (View) field(chain.getThisObject(), "mView");
                    long version = view.getContext().getPackageManager()
                            .getPackageInfo("com.android.systemui", 0).getLongVersionCode();
                    shade = new DualShade(chain.getThisObject());
                    log("Attached to SystemUI " + version);
                } catch (Throwable error) {
                    fail(error);
                }
                return result;
            });
            hookExpansion(pager, "updateQSExpandFraction", true);
            hookExpansion(pager, "updateNotifyExpandFraction", false);
            hookNativeFling(notification, "fling", false, 3);
            Class<?> qsAnimator = Class.forName(
                    "com.oplus.systemui.plugins.qs.animator.QSPanelAnimatorManager", false, loader);
            hookNativeFling(qsAnimator, "onFling", true, 1);
            hookAllMethods(qsAnimator, "onTouchMove", chain -> {
                if (shade != null && shade.dispatchingQs && shade.dualVisible) {
                    try {
                        // This is a touch target, not an animated spring output. Start the other
                        // native collapse on the upward drag, rather than waiting for ACTION_UP.
                        if (!(boolean) chain.getArg(2) && (float) chain.getArg(0)
                                < (float) call(chain.getThisObject(), "getDefaultSettingEngine")) {
                            shade.onFling(true, false);
                        }
                    } catch (Throwable error) {
                        fail(error);
                    }
                }
                return chain.proceed();
            });
            XposedInterface.Hooker finishOpeningGesture = chain -> {
                // Gesture completion contains a second, independent overlap-collapse policy.
                DualShade current = shade;
                boolean entered = current != null && current.active() && (boolean) chain.getArg(1);
                if (entered) current.expansionCallbackDepth++;
                try {
                    return chain.proceed();
                } finally {
                    if (entered) current.expansionCallbackDepth--;
                }
            };
            hookAllMethods(pager, "notifySeparateQSEndMotionEvent", finishOpeningGesture);
            hookAllMethods(pager, "notifyNTEndMotionEvent", finishOpeningGesture);
            XposedInterface.Hooker preventOverlapCollapse = chain -> {
                if (shade != null && shade.active() && shade.expansionCallbackDepth > 0) return null;
                return chain.proceed();
            };
            hookAllMethods(notification, "collapseNotifPanelWithoutAnimate", preventOverlapCollapse);
            hookAllMethods(qs, "collapseQSPanel", preventOverlapCollapse);
            Class<?> qsHost = Class.forName(qs.getName() + "$SeparateQSHost", false, loader);
            hookAllMethods(qsHost, "getNtIsFullCollapsed", chain -> {
                // QS otherwise intercepts every tile tap when notifications are expanded.
                if (shade != null && shade.dispatchingQs && shade.active() && shade.dualVisible) return true;
                return chain.proceed();
            });
            hookAllMethods(notification, "updateVisibility$9", chain -> {
                Object result = chain.proceed();
                if (shade != null) shade.refreshSafely();
                return result;
            });
            hookAllMethods(pager, "updateNotificationPanelAlpha", chain -> {
                if (shade != null && shade.active() && shade.dualVisible) {
                    Object[] args = chain.getArgs().toArray();
                    args[1] = 1f;
                    return chain.proceed(args);
                }
                return chain.proceed();
            });
            Class<?> touch = Class.forName(PAGER + "$TouchHandler", false, loader);
            hookAllMethods(touch, "onInterceptTouchEvent", chain -> {
                // Both native page roots cover the screen, even where they draw nothing.
                // Let our touch handler choose the pane instead of the topmost page root.
                if (shade != null) {
                    if (((MotionEvent) chain.getArg(0)).getActionMasked() == MotionEvent.ACTION_DOWN) {
                        // Finish the opening gesture natively before routing new gestures.
                        shade.routingTouch = shade.active() && shade.dualVisible;
                    }
                    if (shade.routingTouch && shade.active()) return true;
                }
                return chain.proceed();
            });
            hookAllMethods(touch, "onTouchEvent", chain -> {
                if (shade == null || !shade.routingTouch || !shade.active()) return chain.proceed();
                MotionEvent event = (MotionEvent) chain.getArg(0);
                DualShade current = shade;
                try {
                    return current.dispatch(event);
                } catch (Throwable error) {
                    fail(error);
                } finally {
                    if (event.getActionMasked() == MotionEvent.ACTION_UP
                            || event.getActionMasked() == MotionEvent.ACTION_CANCEL) {
                        current.routingTouch = false;
                    }
                }
                return chain.proceed();
            });
            log("Hooks installed; API=" + getApiVersion() + "; framework=" + getFrameworkVersion());
        } catch (Throwable error) {
            fail(error);
        }
    }

    private void hookAllMethods(Class<?> type, String name, XposedInterface.Hooker hooker) {
        int count = 0;
        for (Method method : type.getDeclaredMethods()) {
            if (method.getName().equals(name)) {
                hooks.add(hook(method).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept(hooker));
                count++;
            }
        }
        if (count == 0) throw new NoSuchMethodError(type.getName() + "#" + name);
    }

    private void hookNativeFling(Class<?> type, String name, boolean qs, int expandArgument) {
        hookAllMethods(type, name, chain -> {
            if (shade != null) {
                try {
                    shade.onFling(qs, (boolean) chain.getArg(expandArgument));
                } catch (Throwable error) {
                    fail(error);
                }
            }
            return chain.proceed();
        });
    }

    private void hookExpansion(Class<?> pager, String name, boolean qs) {
        hookAllMethods(pager, name, chain -> {
            DualShade current = shade;
            boolean entered = current != null && current.active();
            if (entered) current.expansionCallbackDepth++;
            try {
                return chain.proceed();
            } finally {
                if (entered) {
                    current.expansionCallbackDepth--;
                    try {
                        current.onExpansion(qs, (float) chain.getArg(0));
                    } catch (Throwable error) {
                        fail(error);
                    }
                }
            }
        });
    }

    private void fail(Throwable error) {
        log(Log.getStackTraceString(error));
        DualShade current = shade;
        shade = null;
        for (XposedInterface.HookHandle handle : hooks) handle.unhook();
        hooks.clear();
        if (current != null) {
            current.disabled = true;
            current.restore();
        }
    }

    private static Field findField(Class<?> clazz, String name) {
        Map<String, Field> fields = FIELDS.computeIfAbsent(clazz, type -> new HashMap<>());
        Field field = fields.get(name);
        if (field == null) {
            for (Class<?> type = clazz; type != null; type = type.getSuperclass()) {
                try {
                    field = type.getDeclaredField(name);
                    field.setAccessible(true);
                    fields.put(name, field);
                    break;
                } catch (NoSuchFieldException ignored) {
                    // Private fields may belong to a superclass.
                }
            }
        }
        return field;
    }

    private static Object field(Object object, String name) {
        Field field = findField(object.getClass(), name);
        try {
            if (field == null) throw new NoSuchFieldException(object.getClass().getName() + "#" + name);
            return field.get(object);
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("Cannot read " + name, error);
        }
    }

    private static Object fieldOrNull(Object object, String name) {
        if (object == null) return null;
        Field field = findField(object.getClass(), name);
        if (field == null) return null;
        try {
            return field.get(object);
        } catch (ReflectiveOperationException ignored) {
            return null;
        }
    }

    private static boolean setFieldOrIgnore(Object object, String name, Object value) {
        if (object == null) return false;
        Field field = findField(object.getClass(), name);
        if (field == null) return false;
        try {
            field.set(object, value);
            return true;
        } catch (ReflectiveOperationException ignored) {
            return false;
        }
    }

    private static Object call(Object object, String name, Object... args) {
        Map<String, Method> methods = METHODS.computeIfAbsent(object.getClass(), type -> new HashMap<>());
        Method method = methods.get(name);
        try {
            if (method == null) {
                for (Class<?> type = object.getClass(); type != null && method == null; type = type.getSuperclass()) {
                    for (Method candidate : type.getDeclaredMethods()) {
                        if (!candidate.getName().equals(name) || candidate.getParameterCount() != args.length) continue;
                        Class<?>[] types = candidate.getParameterTypes();
                        boolean matches = true;
                        for (int i = 0; i < types.length; i++) {
                            if (!(args[i] == null && !types[i].isPrimitive()
                                    || types[i].isInstance(args[i])
                                    || types[i] == boolean.class && args[i] instanceof Boolean
                                    || types[i] == float.class && args[i] instanceof Float)) {
                                matches = false;
                                break;
                            }
                        }
                        if (matches) {
                            method = candidate;
                            method.setAccessible(true);
                            methods.put(name, method);
                            break;
                        }
                    }
                }
                if (method == null) throw new NoSuchMethodException(object.getClass().getName() + "#" + name);
            }
            return method.invoke(object, args);
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("Cannot call " + name, error);
        }
    }

    private static View findView(View root, String name) {
        if (root == null) return null;
        int id = root.getResources().getIdentifier(name, "id", "com.android.systemui");
        return root.findViewById(id);
    }

    private void log(String message) {
        Log.i(TAG, message);
        log(Log.INFO, TAG, message);
    }

    private final class DualShade {
        private final Object controller;
        private final Object notificationController;
        private final Object qsManager;
        private final View notificationView;
        private final View content;
        private final View stack;
        private View lastSimpleHeader;
        private View lastQsPanelView;
        private View duplicateIcons;
        private View duplicateFakeStatus;
        private View duplicateFakeIcons;
        private View duplicateFakeClock;
        private View duplicateFakeDynamic;
        private View duplicateQsClock;
        private View duplicateQsDate;
        private View qsContainer;
        private final Map<View, Float> originalQsChildTranslations = new WeakHashMap<>();
        private final View pagerView;
        private final Class<?> notificationRow;
        private final float originalTranslation;
        private float originalIconsAlpha;
        private float originalFakeStatusTranslationX;
        private float originalFakeIconsAlpha;
        private float originalFakeClockAlpha;
        private float originalFakeDynamicAlpha;
        private float originalQsClockAlpha;
        private float originalQsDateAlpha;
        private final Map<Object, int[]> savedBlurColors = new WeakHashMap<>();
        private final Map<Object, Object> blurConfigToProxy = new WeakHashMap<>();
        private boolean blurLogEmitted;
        private int leader; // 0: closed, 1: notifications, 2: QS
        private int expansionCallbackDepth;
        private float notifyFraction;
        private float qsFraction;
        private boolean syncing;
        private boolean closing;
        private boolean dualVisible;
        private boolean touchOnQs;
        private boolean touchOnLeftBlank;
        private float downX;
        private float downY;
        private boolean movedBeyondSlop;
        private final int touchSlop;
        private boolean routingTouch;
        private boolean dispatchingQs;
        private boolean disabled;

        DualShade(Object controller) {
            this.controller = controller;
            notificationController = field(controller, "notificationPanelViewController");
            qsManager = field(controller, "separateQSManager");
            notificationView = (View) field(controller, "notificationPanelView");
            pagerView = (View) field(controller, "mView");
            content = findView(notificationView, "notification_container_parent");
            stack = findView(notificationView, "notification_stack_scroller");
            try {
                notificationRow = Class.forName(
                    "com.android.systemui.statusbar.notification.row.ExpandableNotificationRow",
                    false, notificationView.getClass().getClassLoader());
            } catch (ClassNotFoundException error) {
                throw new IllegalStateException("Notification row class missing", error);
            }
            if (content == null || stack == null) throw new IllegalStateException("Notification views missing");
            originalTranslation = content.getTranslationX();
            touchSlop = ViewConfiguration.get(pagerView.getContext()).getScaledTouchSlop();
            content.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> refreshSafely());
        }

        boolean active() {
            return !disabled
                    && pagerView.getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE
                    && !(boolean) call(controller, "isKeyguardVisible$1")
                    && (boolean) call(call(field(controller, "separateNotificationAndQSState"),
                            "getEnableSeparateNotificationAndQS"), "getValue");
        }

        void onExpansion(boolean qs, float fraction) {
            if (qs) qsFraction = fraction;
            else notifyFraction = fraction;
            if (syncing || !active()) return;
            // Native expand emits a zero-height update before its global-layout fling.
            if (!qs && fraction <= 0f && (boolean) field(notificationController, "mInstantExpanding")) return;
            if (fraction > 0f && !dualVisible) onFling(qs, true);
            if (dualVisible && notifyFraction <= 0f && qsFraction <= 0f) {
                dualVisible = false;
                closing = false;
                leader = 0;
                log("Both native panes collapsed");
            }
            // Do not feed either spring's output into the other animator.
            refresh();
        }

        void onFling(boolean qs, boolean expand) {
            if (syncing || !active() || expansionCallbackDepth > 0) return;
            if (expand ? dualVisible && !closing : !dualVisible || closing) return;
            leader = qs ? 2 : 1;
            dualVisible = true;
            closing = !expand;
            syncing = true;
            try {
                if (qs) {
                    if (expand) call(notificationController, "expand", true);
                    else call(notificationController, "collapse", false, 1f, "dual shade native sync");
                } else {
                    if (expand) call(qsManager, "expandQSPanel", true);
                    else call(qsManager, "collapseQSPanel", true, true, false, null);
                }
                log("Native " + (expand ? "expand" : "collapse") + "; leader=" + leader);
            } finally {
                syncing = false;
            }
        }

        void refreshSafely() {
            try {
                refresh();
            } catch (Throwable error) {
                fail(error);
            }
        }

        void refresh() {
            if (!active()) {
                boolean wasDualVisible = dualVisible;
                int previousLeader = leader;
                restore();
                dualVisible = false;
                closing = false;
                leader = 0;
                if (wasDualVisible) {
                    if (previousLeader == 2 && !(boolean) call(controller, "isKeyguardVisible$1")) {
                        call(notificationController, "collapseNotifPanelWithoutAnimate");
                    } else {
                        call(qsManager, "collapseQSPanel", false, true, false, null);
                    }
                }
                return;
            }
            View qs = (View) field(controller, "qsPanelView");
            if (dualVisible) {
                notificationView.setVisibility(View.VISIBLE);
                call(notificationView, "setTransitionAlpha", 1f);
                notificationView.setTranslationX(0f);
                if (qs != null) {
                    call(qs, "setTransitionAlpha", 1f);
                    qs.setTranslationX(0f);
                }
            }
            if (qs != lastQsPanelView) {
                lastQsPanelView = qs;
                qsContainer = null;
                duplicateQsClock = null;
                duplicateQsDate = null;
                originalQsChildTranslations.clear();
            }
            if (qs != null && (qsContainer == null || !qsContainer.isAttachedToWindow())) {
                qsContainer = findView(qs, "qs_container_area_layout");
            }
            // Place notifications and QS body as a symmetrically centered dual-column pair,
            // leaving the top-right status bar and its native transition completely untouched.
            float pagerWidth = pagerView.getWidth();
            View simpleHeader = findView(notificationView, "simple_qs_footer");
            if (simpleHeader != lastSimpleHeader) {
                lastSimpleHeader = simpleHeader;
                duplicateIcons = null;
                duplicateFakeStatus = null;
                duplicateFakeIcons = null;
                duplicateFakeClock = null;
                duplicateFakeDynamic = null;
            }
            View qsColumn = findView(qs, "personal_tiles_container");
            if (pagerWidth > 0f && qsColumn != null && qsColumn.getWidth() > 0) {
                float notifWidth = simpleHeader != null && simpleHeader.getWidth() > 0
                        ? simpleHeader.getWidth() : content.getWidth();
                float notifOrigLeft = simpleHeader != null && simpleHeader.getWidth() > 0
                        ? layoutLeft(simpleHeader) : layoutLeft(content);
                View qsHeader = findView(qs, "header");
                float qsOrigLeft = qsHeader != null && qsHeader.getWidth() > 0
                        ? layoutLeft(qsHeader) : layoutLeft(qsColumn) + qsColumn.getPaddingLeft();
                float qsWidth = qsHeader != null && qsHeader.getWidth() > 0
                        ? qsHeader.getWidth()
                        : qsColumn.getWidth() - qsColumn.getPaddingLeft() - qsColumn.getPaddingRight();
                float gap = Math.round(pagerWidth * 0.028f);
                float totalWidth = notifWidth + gap + qsWidth;
                float outerMargin = Math.max(0f, (pagerWidth - totalWidth) * 0.5f);
                content.setTranslationX(outerMargin - notifOrigLeft);
                if (qsContainer instanceof ViewGroup) {
                    float targetQsLeft = outerMargin + notifWidth + gap;
                    float qsShift = targetQsLeft - qsOrigLeft;
                    shiftQsBodyChildren((ViewGroup) qsContainer, qsShift);
                }
            } else {
                float targetLeft = (rightColumnLeft() - content.getWidth()) * 0.5f;
                content.setTranslationX(targetLeft - layoutLeft(content));
            }
            boolean isNight = (pagerView.getResources().getConfiguration().uiMode
                    & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
            syncNotificationGlass(dualVisible && isNight);
            // The simple header is inflated after the pager's onInit; scope to it, not keyguard/QS.
            if (duplicateIcons == null) {
                duplicateIcons = findView(simpleHeader, "quick_qs_status_icons");
                if (duplicateIcons != null) {
                    originalIconsAlpha = duplicateIcons.getAlpha();
                    log("Left status icons attached");
                }
            }
            if (duplicateIcons != null) duplicateIcons.setAlpha(0f);
            // Suppress the notification panel's own fake status bar transition inside `content`,
            // which would otherwise shift left with `content` during the opening animation.
            if (duplicateFakeStatus == null && simpleHeader != null) {
                duplicateFakeStatus = findView(simpleHeader, "simple_qs_fake_status_layout");
                if (duplicateFakeStatus != null) {
                    originalFakeStatusTranslationX = duplicateFakeStatus.getTranslationX();
                    duplicateFakeIcons = findView(duplicateFakeStatus, "simple_qs_fake_statusbar_icons_container");
                    if (duplicateFakeIcons != null) originalFakeIconsAlpha = duplicateFakeIcons.getAlpha();
                    duplicateFakeClock = findView(duplicateFakeStatus, "oplus_fake_clock_container");
                    if (duplicateFakeClock != null) originalFakeClockAlpha = duplicateFakeClock.getAlpha();
                    duplicateFakeDynamic = findView(duplicateFakeStatus, "simple_qs_fake_dynamic_container");
                    if (duplicateFakeDynamic != null) originalFakeDynamicAlpha = duplicateFakeDynamic.getAlpha();
                }
            }
            if (duplicateFakeStatus != null) {
                duplicateFakeStatus.setTranslationX(originalFakeStatusTranslationX - content.getTranslationX());
            }
            if (duplicateFakeIcons != null) duplicateFakeIcons.setAlpha(0f);
            if (duplicateFakeClock != null) duplicateFakeClock.setAlpha(0f);
            if (duplicateFakeDynamic != null) duplicateFakeDynamic.setAlpha(0f);
            // Hide duplicate clock & date on the right QS header; keep them on the left notification header.
            if (qs != null) {
                if (duplicateQsClock == null || !duplicateQsClock.isAttachedToWindow()) {
                    duplicateQsClock = findView(qs, "oplus_qs_clock");
                    if (duplicateQsClock != null) {
                        originalQsClockAlpha = duplicateQsClock.getAlpha();
                    }
                }
                if (duplicateQsDate == null || !duplicateQsDate.isAttachedToWindow()) {
                    duplicateQsDate = findView(qs, "oplus_qs_date");
                    if (duplicateQsDate != null) {
                        originalQsDateAlpha = duplicateQsDate.getAlpha();
                    }
                }
            }
            if (duplicateQsClock != null) duplicateQsClock.setAlpha(0f);
            if (duplicateQsDate != null) duplicateQsDate.setAlpha(0f);
        }

        float rightColumnLeft() {
            View qs = (View) field(controller, "qsPanelView");
            View column = findView(qs, "personal_tiles_container");
            if (column == null || column.getWidth() == 0) return pagerView.getWidth();
            return layoutLeft(column) + column.getPaddingLeft() + column.getTranslationX();
        }

        private void shiftQsBodyChildren(ViewGroup container, float qsShift) {
            for (int i = 0; i < container.getChildCount(); i++) {
                View child = container.getChildAt(i);
                if (isQsStatusBarView(child)) continue;
                Float orig = originalQsChildTranslations.get(child);
                if (orig == null) {
                    orig = child.getTranslationX();
                    originalQsChildTranslations.put(child, orig);
                }
                child.setTranslationX(orig + qsShift);
            }
        }

        private boolean isQsStatusBarView(View view) {
            if (view == null) return true;
            int id = view.getId();
            if (id == View.NO_ID) return false;
            try {
                String entry = view.getResources().getResourceEntryName(id);
                return "qs_status_bar_container_layout".equals(entry)
                        || "separateqs_fake_status_layout".equals(entry)
                        || "qs_land_guide_line".equals(entry)
                        || entry.contains("privacy");
            } catch (Throwable ignored) {
                return false;
            }
        }

        float layoutLeft(View view) {
            // Screen coordinates include the native closing scale/translation; layout coordinates do not.
            float left = 0f;
            while (view != pagerView) {
                left += view.getLeft();
                if (!(view.getParent() instanceof View)) break;
                view = (View) view.getParent();
                left -= view.getScrollX();
            }
            return left;
        }

        boolean notificationContentAt(MotionEvent event) {
            int[] location = new int[2];
            stack.getLocationOnScreen(location);
            View child = (View) call(stack, "getChildAtPosition", event.getRawX() - location[0],
                    false, false, event.getRawY() - location[1]);
            if (child != null) {
                if (notificationRow.isInstance(child)) return true;
                if (interactiveAt(child, event)) return true;
            }
            return interactiveAt(content, event);
        }

        boolean interactiveAt(View view, MotionEvent event) {
            // Row/scroll hit-testing is handled above, not by the full-height stack's touchability.
            if (view == stack || !view.isShown() || view.getAlpha() == 0f) return false;
            Rect bounds = new Rect();
            if (!view.getGlobalVisibleRect(bounds)
                    || !bounds.contains((int) event.getRawX(), (int) event.getRawY())) return false;
            if (view.isEnabled() && (view.isClickable() || view.isLongClickable())) return true;
            if (view instanceof ViewGroup) {
                ViewGroup group = (ViewGroup) view;
                for (int i = 0; i < group.getChildCount(); i++) {
                    if (interactiveAt(group.getChildAt(i), event)) return true;
                }
            }
            return false;
        }

        boolean dispatch(MotionEvent event) {
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                // Strictly route right half to QS and left half to notifications so swiping
                // on one side never drags or pages the opposite panel.
                touchOnQs = event.getRawX() >= rightColumnLeft();
                touchOnLeftBlank = !touchOnQs && !notificationContentAt(event);
                downX = event.getRawX();
                downY = event.getRawY();
                movedBeyondSlop = false;
                leader = touchOnQs ? 2 : 1;
            } else if (touchOnLeftBlank && action == MotionEvent.ACTION_MOVE && !movedBeyondSlop) {
                float dx = event.getRawX() - downX;
                float dy = event.getRawY() - downY;
                if (dx * dx + dy * dy > (float) touchSlop * touchSlop) {
                    movedBeyondSlop = true;
                }
            }
            if (touchOnQs) {
                dispatchingQs = true;
                try {
                    return (boolean) call(qsManager, "dispatchTouchEvent", event);
                } finally {
                    dispatchingQs = false;
                }
            }
            if (touchOnLeftBlank) {
                boolean handled = notificationView.dispatchTouchEvent(event);
                if (action == MotionEvent.ACTION_UP && !movedBeyondSlop && dualVisible && !closing) {
                    onFling(false, false);
                    call(notificationController, "collapse", false, 1f, "dual shade blank tap");
                    return true;
                }
                return handled;
            }
            // Bypass the panel's old, centered QS hit region, preserving native row gestures.
            int[] location = new int[2];
            content.getLocationOnScreen(location);
            MotionEvent translated = MotionEvent.obtain(event);
            translated.setLocation(event.getRawX() - location[0], event.getRawY() - location[1]);
            try {
                return content.dispatchTouchEvent(translated);
            } finally {
                translated.recycle();
            }
        }

        void syncNotificationGlass(boolean unify) {
            try {
                if (!unify) {
                    restoreNotificationGlass();
                    return;
                }
                if (!(stack instanceof ViewGroup)) return;
                applyGlassRecursive(stack);
            } catch (Throwable error) {
                if (!blurLogEmitted) {
                    blurLogEmitted = true;
                    log("Glass sync skipped: " + error);
                }
            }
        }

        private void applyGlassRecursive(View view) {
            if (view == null) return;
            if (view.getClass().getName().endsWith(".NotificationBackgroundView")) {
                Object ext = fieldOrNull(view, "mExt");
                Object proxy = fieldOrNull(ext, "viewBlurProxy");
                if (proxy != null) {
                    boolean changed = false;
                    Object mainConfig = fieldOrNull(proxy, "blurConfig");
                    if (mainConfig != null && unifyBlurConfig(mainConfig, proxy)) changed = true;
                    Object multiHelper = fieldOrNull(proxy, "multiPlatformBlurHelper");
                    Object configMap = fieldOrNull(multiHelper, "configMap");
                    if (configMap instanceof Map) {
                        for (Object cfg : ((Map<?, ?>) configMap).values()) {
                            if (cfg != null && unifyBlurConfig(cfg, proxy)) changed = true;
                        }
                    }
                    if (changed) {
                        call(proxy, "applyBlurConfig");
                        view.invalidate();
                    }
                }
                return;
            }
            if (view instanceof ViewGroup) {
                ViewGroup group = (ViewGroup) view;
                for (int i = 0; i < group.getChildCount(); i++) {
                    applyGlassRecursive(group.getChildAt(i));
                }
            }
        }

        private boolean unifyBlurConfig(Object config, Object proxy) {
            Object platformMix = fieldOrNull(config, "platformMixConfig");
            Object fg = fieldOrNull(platformMix, "foregroundShaderParam");
            Object bg = fieldOrNull(platformMix, "backgroundShaderParam");
            Object motionMix = fieldOrNull(config, "motionBlurMixConfig");
            Object mixColor = fieldOrNull(motionMix, "mixColor");
            if (!savedBlurColors.containsKey(config)) {
                int[] orig = new int[] {
                    intField(config, "blurColor"),
                    intField(fg, "topLayerColor"),
                    intField(fg, "bottomLayerColor"),
                    intField(bg, "topLayerColor"),
                    intField(bg, "bottomLayerColor"),
                    intField(mixColor, "topLayerColor"),
                    intField(mixColor, "bottomLayerColor")
                };
                savedBlurColors.put(config, orig);
                blurConfigToProxy.put(config, proxy);
            }
            boolean changed = false;
            // Match right QS smooth muted-gray glass tone without white glare, keeping text crisp.
            changed |= setIntIfDifferent(config, "blurColor", 0x85787878);
            changed |= setIntIfDifferent(fg, "topLayerColor", 0x80848484);
            changed |= setIntIfDifferent(fg, "bottomLayerColor", 0x28505050);
            changed |= setIntIfDifferent(bg, "topLayerColor", 0x5C747474);
            changed |= setIntIfDifferent(bg, "bottomLayerColor", 0x28585858);
            changed |= setIntIfDifferent(mixColor, "topLayerColor", 0x807C7C7C);
            changed |= setIntIfDifferent(mixColor, "bottomLayerColor", 0x28505050);
            return changed;
        }

        private void restoreNotificationGlass() {
            if (savedBlurColors.isEmpty()) return;
            for (Map.Entry<Object, int[]> entry : savedBlurColors.entrySet()) {
                Object config = entry.getKey();
                int[] orig = entry.getValue();
                if (config == null || orig == null) continue;
                Object platformMix = fieldOrNull(config, "platformMixConfig");
                Object fg = fieldOrNull(platformMix, "foregroundShaderParam");
                Object bg = fieldOrNull(platformMix, "backgroundShaderParam");
                Object motionMix = fieldOrNull(config, "motionBlurMixConfig");
                Object mixColor = fieldOrNull(motionMix, "mixColor");
                setFieldOrIgnore(config, "blurColor", orig[0]);
                setFieldOrIgnore(fg, "topLayerColor", orig[1]);
                setFieldOrIgnore(fg, "bottomLayerColor", orig[2]);
                setFieldOrIgnore(bg, "topLayerColor", orig[3]);
                setFieldOrIgnore(bg, "bottomLayerColor", orig[4]);
                setFieldOrIgnore(mixColor, "topLayerColor", orig[5]);
                setFieldOrIgnore(mixColor, "bottomLayerColor", orig[6]);
                Object proxy = blurConfigToProxy.get(config);
                if (proxy != null) {
                    try {
                        call(proxy, "applyBlurConfig");
                    } catch (Throwable ignored) {
                        // Best-effort restore.
                    }
                }
            }
            savedBlurColors.clear();
            blurConfigToProxy.clear();
        }

        private int intField(Object obj, String name) {
            Object v = fieldOrNull(obj, name);
            return v instanceof Integer ? (Integer) v : 0;
        }

        private boolean setIntIfDifferent(Object obj, String name, int target) {
            if (obj == null) return false;
            Object current = fieldOrNull(obj, name);
            if (!(current instanceof Integer) || (Integer) current == target) return false;
            return setFieldOrIgnore(obj, name, target);
        }

        void restore() {
            content.setTranslationX(originalTranslation);
            for (Map.Entry<View, Float> entry : originalQsChildTranslations.entrySet()) {
                View child = entry.getKey();
                Float orig = entry.getValue();
                if (child != null && orig != null) child.setTranslationX(orig);
            }
            originalQsChildTranslations.clear();
            if (duplicateIcons != null) duplicateIcons.setAlpha(originalIconsAlpha);
            if (duplicateFakeStatus != null) duplicateFakeStatus.setTranslationX(originalFakeStatusTranslationX);
            if (duplicateFakeIcons != null) duplicateFakeIcons.setAlpha(originalFakeIconsAlpha);
            if (duplicateFakeClock != null) duplicateFakeClock.setAlpha(originalFakeClockAlpha);
            if (duplicateFakeDynamic != null) duplicateFakeDynamic.setAlpha(originalFakeDynamicAlpha);
            if (duplicateQsClock != null) duplicateQsClock.setAlpha(originalQsClockAlpha);
            if (duplicateQsDate != null) duplicateQsDate.setAlpha(originalQsDateAlpha);
            try {
                restoreNotificationGlass();
            } catch (Throwable ignored) {
                // Best-effort restore.
            }
        }
    }
}
