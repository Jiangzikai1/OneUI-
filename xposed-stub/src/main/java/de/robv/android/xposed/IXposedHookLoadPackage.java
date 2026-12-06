package de.robv.android.xposed;

/** 编译期桩：运行期由 LSPosed / Vector 注入真实实现，因此 compileOnly 不打包。 */
public interface IXposedHookLoadPackage {
    void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) throws Throwable;
}
