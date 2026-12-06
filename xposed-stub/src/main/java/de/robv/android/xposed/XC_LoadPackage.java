package de.robv.android.xposed;

public final class XC_LoadPackage {

    public static final class LoadPackageParam {
        public String packageName;
        public String processName;
        public ClassLoader classLoader;
        /** android.content.pm.ApplicationInfo 在运行期由框架提供，桩里用 Object 占位 */
        public Object appInfo;
        public boolean isFirstApplication;
    }
}
