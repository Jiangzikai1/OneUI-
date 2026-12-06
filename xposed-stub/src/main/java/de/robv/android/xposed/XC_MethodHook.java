package de.robv.android.xposed;

import java.lang.reflect.Member;

public class XC_MethodHook {

    protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
    }

    protected void afterHookedMethod(MethodHookParam param) throws Throwable {
    }

    public static class MethodHookParam {
        public Member method;
        public Object thisObject;
        public Object[] args;
        public Throwable getThrowable() { return null; }
        public void setThrowable(Throwable t) { }
        public Object getResult() { return null; }
        public void setResult(Object result) { }
    }

    public class Unhook {
        public void unhook() { }
    }
}
