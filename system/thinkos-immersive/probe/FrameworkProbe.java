package moe.kiwi.thinkos.probe;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Map;

/** Inspect API 27 definitions in a separate shell process. Never initialize a target class or invoke a hook. */
public final class FrameworkProbe {
    private static Class<?> type(String name) throws ClassNotFoundException {
        return Class.forName(name, false, FrameworkProbe.class.getClassLoader());
    }

    private static void require(boolean present, String message) {
        if (!present) throw new IllegalStateException(message);
    }

    private static Field field(Class<?> owner, String name, Class<?> expected) throws ReflectiveOperationException {
        for (Class<?> current = owner; current != null; current = current.getSuperclass()) {
            Field result;
            try {
                result = current.getDeclaredField(name);
            } catch (NoSuchFieldException inherited) {
                continue;
            }
            require(!Modifier.isStatic(result.getModifiers()) && expected.isAssignableFrom(result.getType()),
                    "Unexpected field type or modifiers: " + result);
            return result;
        }
        throw new NoSuchFieldException(owner.getName() + "." + name);
    }

    private static Method method(Class<?> owner, String name, Class<?> result, Class<?>... params)
            throws ReflectiveOperationException {
        Method found = owner.getDeclaredMethod(name, params);
        require(!Modifier.isStatic(found.getModifiers()) && found.getReturnType() == result,
                "Unexpected instance method: " + found);
        return found;
    }

    private static void publicMethod(Class<?> owner, boolean isStatic, String name, Class<?> result,
                                     Class<?>... params) throws ReflectiveOperationException {
        Method found = owner.getMethod(name, params);
        require(found.getReturnType() == result && Modifier.isStatic(found.getModifiers()) == isStatic,
                "Unexpected public method: " + found);
    }

    public static void main(String[] args) throws Exception {
        String policyPrefix = "com.android.server.policy.";
        Class<?> policy = type(policyPrefix + "PhoneWindowManager");
        Class<?> gestures = type(policyPrefix + "SystemGesturesPointerEventListener");
        Class<?> callbacks = type(gestures.getName() + "$Callbacks");
        Class<?> window = type("com.android.server.wm.WindowState");
        Class<?> wm = type("com.android.server.wm.WindowManagerService");
        Class<?> windowApi = type("android.view.WindowManagerPolicy$WindowState");
        Class<?> params = type("android.view.WindowManager$LayoutParams");
        Class<?> context = type("android.content.Context");
        Class<?> handler = type("android.os.Handler");

        method(policy, "requestTransientBars", void.class, windowApi);
        method(policy, "updateSystemBarsLw", int.class, windowApi, int.class, int.class);
        require(windowApi.isAssignableFrom(window), "WindowState does not implement the policy window interface");
        field(policy, "mFocusedWindow", windowApi);
        field(policy, "mContext", context);
        field(policy, "mHandler", handler);
        gestures.getDeclaredConstructor(context, callbacks);
        field(gestures, "mCallbacks", callbacks);
        field(gestures, "mDownX", float[].class);
        field(gestures, "mDownY", float[].class);
        method(callbacks, "onSwipeFromBottom", void.class);
        method(callbacks, "onSwipeFromLeft", void.class);

        // Java's getDeclaredClasses omits anonymous classes. The runtime module hooks the actual
        // instance; this static probe checks the firmware's numbered policy callback definitions.
        String candidate = null;
        for (int index = 1; index <= 128; index++) {
            Class<?> implementation;
            try {
                implementation = type(policy.getName() + "$" + index);
            } catch (ClassNotFoundException absent) {
                continue;
            }
            if (!callbacks.isAssignableFrom(implementation)) continue;
            require(!Modifier.isAbstract(implementation.getModifiers()), "Abstract policy callback: " + implementation);
            field(implementation, "this$0", policy);
            method(implementation, "onSwipeFromBottom", void.class);
            method(implementation, "onSwipeFromLeft", void.class);
            require(candidate == null, "Multiple policy callbacks; inspect this ROM");
            candidate = implementation.getName();
        }
        require(candidate != null, "No reviewed anonymous policy callback found");
        method(window, "getOwningPackage", String.class);
        method(window, "getAttrs", params);
        method(window, "isVisibleLw", boolean.class);
        field(window, "mService", wm);
        field(wm, "mWindowMap", Map.class);
        field(wm, "mInputMethodWindow", window);
        Class<?> handle = field(window, "mInputWindowHandle", Object.class).getType();
        field(handle, "touchableRegion", type("android.graphics.Region"));
        for (String name : new String[]{"width", "height", "type"}) field(params, name, int.class);
        publicMethod(params, false, "getTitle", CharSequence.class);
        Class<?> input = type("android.hardware.input.InputManager");
        publicMethod(input, true, "getInstance", input);
        publicMethod(input, false, "injectInputEvent", boolean.class, type("android.view.InputEvent"), int.class);
        publicMethod(type("android.os.SystemProperties"), true, "get", String.class, String.class, String.class);
        System.out.println("Matched API 27 immersive framework signatures; policy callback " + candidate);
    }
}
