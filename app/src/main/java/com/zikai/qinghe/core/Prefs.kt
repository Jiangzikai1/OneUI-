package com.zikai.qinghe.core

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.security.KeyStore
import java.util.concurrent.CopyOnWriteArraySet
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 应用设置存储。
 *
 * 不用系统 SharedPreferences：本机装了 LSPosed 且轻盒作为 Xposed 模块时，模块的
 * SharedPreferences 会被重定向到 /data/misc/apexdata/<id>/prefs/<pkg>/；一旦 LSPosed /
 * Magisk 守护异常（新进程没有注入），同一份设置会落到 /data/user/0 下的旧文件，
 * 表现为开关、WiFi 账号、钉钉配置全部“丢失”或被旧值覆盖。改为直接读写应用
 * filesDir 下的自有文件，与 LSPosed 是否注入无关。
 *
 * 文件格式：UTF-8 文本，每行 `类型\t键\t值`（字符串值用 Base64，避免换行/转义问题）。
 * 首次运行（文件不存在）从旧 SharedPreferences("qinghe") 迁移一次（有 LSPosed 时读到的是真实设置）。
 * apply()/commit() 都是同步原子写（临时文件 + rename + fsync），进程被杀或断电不会丢已保存的配置。
 */
object Prefs {

    private const val TAG = "QinghePrefs"
    private const val FILE_NAME = "qinghe_settings.dat"
    private const val LEGACY_NAME = "qinghe"

    @Volatile
    private var store: FileStore? = null

    fun of(ctx: Context): SharedPreferences {
        store?.let { return it }
        return synchronized(this) {
            store ?: create(ctx).also { store = it }
        }
    }

    private fun create(ctx: Context): FileStore {
        val app = ctx.applicationContext ?: ctx
        val dir = runCatching { app.filesDir }.getOrNull()
            ?: runCatching { ctx.filesDir }.getOrNull()
            ?: File("/data/user/0/${app.packageName}/files")
        val file = File(dir, FILE_NAME)
        val legacy = runCatching {
            app.getSharedPreferences(LEGACY_NAME, Context.MODE_PRIVATE)
        }.getOrNull()
        return FileStore(file, legacy)
    }
}

/** 自定义文件型 SharedPreferences（见 Prefs 注释）。 */
private class FileStore(
    private val file: File,
    legacy: SharedPreferences?
) : SharedPreferences {

    private val lock = Any()
    private val data = HashMap<String, Any>()
    private val listeners = CopyOnWriteArraySet<SharedPreferences.OnSharedPreferenceChangeListener>()

    private val TAG = "QinghePrefs"

    init {
        val existed = file.exists()
        loadLocked()
        if (!existed && legacy != null) migrateFromLegacyLocked(legacy)
    }

    // ---------------- 读 ----------------

    override fun getAll(): MutableMap<String, *> = synchronized(lock) { HashMap(data) }

    override fun getString(key: String, defValue: String?): String? =
        synchronized(lock) { data[key] as? String ?: defValue }

    @Suppress("UNCHECKED_CAST")
    override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? =
        synchronized(lock) { (data[key] as? Set<String>)?.toMutableSet() ?: defValues }

    override fun getInt(key: String, defValue: Int): Int =
        synchronized(lock) { data[key] as? Int ?: defValue }

    override fun getLong(key: String, defValue: Long): Long =
        synchronized(lock) { data[key] as? Long ?: defValue }

    override fun getFloat(key: String, defValue: Float): Float =
        synchronized(lock) { data[key] as? Float ?: defValue }

    override fun getBoolean(key: String, defValue: Boolean): Boolean =
        synchronized(lock) { data[key] as? Boolean ?: defValue }

    override fun contains(key: String): Boolean = synchronized(lock) { data.containsKey(key) }

    // ---------------- 写 ----------------

    override fun edit(): SharedPreferences.Editor = Editor()

    override fun registerOnSharedPreferenceChangeListener(
        listener: SharedPreferences.OnSharedPreferenceChangeListener?
    ) {
        if (listener != null) listeners.add(listener)
    }

    override fun unregisterOnSharedPreferenceChangeListener(
        listener: SharedPreferences.OnSharedPreferenceChangeListener?
    ) {
        if (listener != null) listeners.remove(listener)
    }

    private inner class Editor : SharedPreferences.Editor {
        private val changes = LinkedHashMap<String, Any?>()
        private var clearAll = false

        override fun putString(key: String, value: String?): SharedPreferences.Editor {
            changes[key] = value
            return this
        }

        override fun putStringSet(key: String, values: MutableSet<String>?): SharedPreferences.Editor {
            changes[key] = values?.toSet()
            return this
        }

        override fun putInt(key: String, value: Int): SharedPreferences.Editor {
            changes[key] = value
            return this
        }

        override fun putLong(key: String, value: Long): SharedPreferences.Editor {
            changes[key] = value
            return this
        }

        override fun putFloat(key: String, value: Float): SharedPreferences.Editor {
            changes[key] = value
            return this
        }

        override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor {
            changes[key] = value
            return this
        }

        override fun remove(key: String): SharedPreferences.Editor {
            changes[key] = null
            return this
        }

        override fun clear(): SharedPreferences.Editor {
            clearAll = true
            return this
        }

        override fun commit(): Boolean = applyInternal()

        override fun apply() {
            applyInternal()
        }

        private fun applyInternal(): Boolean {
            val changedKeys = ArrayList<String>()
            synchronized(lock) {
                if (clearAll) {
                    changedKeys.addAll(data.keys)
                    data.clear()
                    clearAll = false
                }
                for ((k, v) in changes) {
                    val old = data[k]
                    if (v == null) {
                        if (data.remove(k) != null) changedKeys.add(k)
                    } else if (old != v) {
                        data[k] = v
                        changedKeys.add(k)
                    }
                }
                changes.clear()
                if (changedKeys.isNotEmpty()) persistLocked()
            }
            for (k in changedKeys) {
                listeners.forEach { l ->
                    runCatching { l.onSharedPreferenceChanged(this@FileStore, k) }
                }
            }
            return true
        }
    }

    // ---------------- 落盘 / 读取 ----------------

    private fun persistLocked() {
        runCatching {
            val dir = file.parentFile
            if (dir != null && !dir.exists()) dir.mkdirs()
            val tmp = File(dir, file.name + ".tmp")
            val sb = StringBuilder("# qinghe prefs v1\n")
            for ((k, v) in data) {
                when (v) {
                    is Boolean -> sb.append("B\t").append(k).append('\t').append(if (v) "1" else "0").append('\n')
                    is Int -> sb.append("I\t").append(k).append('\t').append(v).append('\n')
                    is Long -> sb.append("L\t").append(k).append('\t').append(v).append('\n')
                    is Float -> sb.append("F\t").append(k).append('\t').append(v).append('\n')
                    is String -> sb.append("S\t").append(k).append('\t').append(
                        Base64.encodeToString(v.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
                    ).append('\n')
                    is Set<*> -> {
                        val joined = v.filterIsInstance<String>().joinToString("\u0001") {
                            Base64.encodeToString(it.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
                        }
                        sb.append("T\t").append(k).append('\t').append(joined).append('\n')
                    }
                }
            }
            FileOutputStream(tmp).use { out ->
                out.write(sb.toString().toByteArray(Charsets.UTF_8))
                out.flush()
                runCatching { out.fd.sync() }
            }
            if (!tmp.renameTo(file)) {
                file.delete()
                if (!tmp.renameTo(file)) {
                    tmp.copyTo(file, overwrite = true)
                    tmp.delete()
                }
            }
        }.onFailure { Log.e(TAG, "写入设置失败: ${it.message}") }
    }

    private fun loadLocked() {
        if (!file.exists()) return
        runCatching {
            file.forEachLine { line ->
                if (line.isBlank() || line.startsWith("#")) return@forEachLine
                val parts = line.split('\t', limit = 3)
                if (parts.size < 3) return@forEachLine
                val type = parts[0]
                val key = parts[1]
                val raw = parts[2]
                when (type) {
                    "B" -> data[key] = raw == "1"
                    "I" -> raw.toIntOrNull()?.let { data[key] = it }
                    "L" -> raw.toLongOrNull()?.let { data[key] = it }
                    "F" -> raw.toFloatOrNull()?.let { data[key] = it }
                    "S" -> data[key] = String(Base64.decode(raw, Base64.NO_WRAP), Charsets.UTF_8)
                    "T" -> {
                        val set = raw.split('\u0001').filter { it.isNotEmpty() }.map {
                            String(Base64.decode(it, Base64.NO_WRAP), Charsets.UTF_8)
                        }.toSet()
                        data[key] = set
                    }
                }
            }
        }.onFailure { Log.e(TAG, "读取设置失败: ${it.message}") }
    }

    private fun migrateFromLegacyLocked(legacy: SharedPreferences) {
        runCatching {
            val all = legacy.all
            var n = 0
            for ((k, v) in all) {
                if (v is Boolean || v is Int || v is Long || v is Float || v is String) {
                    data[k] = v
                    n++
                } else if (v is Set<*>) {
                    val s = v.filterIsInstance<String>().toSet()
                    if (s.isNotEmpty()) {
                        data[k] = s
                        n++
                    }
                }
            }
            if (n > 0) {
                persistLocked()
                Log.i(TAG, "已从旧 SharedPreferences 迁移 $n 项设置")
            }
        }.onFailure { Log.e(TAG, "迁移旧设置失败: ${it.message}") }
    }
}

/**
 * 用 AndroidKeyStore 里的 AES-256-GCM 密钥加密保存的密码，无第三方依赖。
 * 注意：Keystore 密钥不可导出，换机/清数据后旧密文无法解密，属预期行为。
 */
object Secrets {

    private const val ALIAS = "qinghe_secret_v1"
    private const val TRANSFORM = "AES/GCM/NoPadding"
    private const val IV_LEN = 12

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(
                ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    fun encrypt(plain: String): String {
        if (plain.isEmpty()) return ""
        return runCatching {
            val cipher = Cipher.getInstance(TRANSFORM)
            cipher.init(Cipher.ENCRYPT_MODE, key())
            val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
            Base64.encodeToString(cipher.iv + ct, Base64.NO_WRAP)
        }.getOrElse {
            Logs.w("secrets", "加密失败，降级明文: ${it.message}")
            Base64.encodeToString(plain.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        }
    }

    fun decrypt(encoded: String): String {
        if (encoded.isEmpty()) return ""
        return runCatching {
            val raw = Base64.decode(encoded, Base64.NO_WRAP)
            if (raw.size <= IV_LEN) return String(raw, Charsets.UTF_8)
            val cipher = Cipher.getInstance(TRANSFORM)
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, raw, 0, IV_LEN))
            String(cipher.doFinal(raw, IV_LEN, raw.size - IV_LEN), Charsets.UTF_8)
        }.getOrElse {
            Logs.w("secrets", "解密失败: ${it.message}")
            ""
        }
    }
}
