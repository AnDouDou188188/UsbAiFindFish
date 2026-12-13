/*
 * Copyright 2017-2022 ayf
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.ayf.utils

import android.content.Context
import android.os.Parcelable
import com.tencent.mmkv.MMKV

/**
 * 全局键值存储工具（基于腾讯 MMKV，替代 SharedPreferences）。
 *
 * MMKV 基于 mmap 实现，读写性能远高于 SharedPreferences，
 * 适合频繁读写的配置项（模型路径、开关状态、特效选择等）。
 *
 * @author Created by ayf on 2022/3/30
 */
object MMKVUtils {

    /** MMKV 默认实例（延迟初始化，首次使用时创建） */
    private val mKv: MMKV by lazy {
        MMKV.defaultMMKV()
    }

    /**
     * 初始化 MMKV，必须在 Application 启动时调用（需传入 ApplicationContext）。
     *
     * @param context 应用上下文
     */
    fun init(context: Context) {
        MMKV.initialize(context.applicationContext)
    }

    /**
     * 保存键值对（自动识别支持的类型）：
     * String / Int / Double / Float / Boolean / Long / ByteArray / Parcelable。
     *
     * @param key 键名
     * @param value 值（不支持的类型将抛出 IllegalStateException）
     */
    fun set(key: String, value: Any) {
        when(value) {
            is String -> mKv.encode(key, value)
            is Int -> mKv.encode(key, value)
            is Double -> mKv.encode(key, value)
            is Float -> mKv.encode(key, value)
            is Boolean -> mKv.encode(key, value)
            is Long -> mKv.encode(key, value)
            is ByteArray -> mKv.encode(key, value)
            is Parcelable -> mKv.encode(key, value)
            else -> throw IllegalStateException("Unsupported value type")
        }
    }

    /**
     * 读取字符串。
     *
     * @param key 键名
     * @param defaultValue 默认值
     * @return 对应值；不存在时返回默认值
     */
    fun getString(key: String, defaultValue: String?=null): String? {
        return mKv.decodeString(key, defaultValue)
    }

    /**
     * 读取整型值。
     *
     * @param key 键名
     * @param defaultValue 默认值
     * @return 对应值；不存在时返回默认值
     */
    fun getInt(key: String, defaultValue: Int=0): Int {
        return mKv.decodeInt(key, defaultValue)
    }

    /**
     * 读取长整型值。
     *
     * @param key 键名
     * @param defaultValue 默认值
     * @return 对应值；不存在时返回默认值
     */
    fun getLong(key: String, defaultValue: Long=0L): Long {
        return mKv.decodeLong(key, defaultValue)
    }

    /**
     * 读取双精度值。
     *
     * @param key 键名
     * @param defaultValue 默认值
     * @return 对应值；不存在时返回默认值
     */
    fun getDouble(key: String, defaultValue: Double=0.0): Double {
        return mKv.decodeDouble(key, defaultValue)
    }

    /**
     * 读取浮点值。
     *
     * @param key 键名
     * @param defaultValue 默认值
     * @return 对应值；不存在时返回默认值
     */
    fun getFloat(key: String, defaultValue: Float=0F): Float {
        return mKv.decodeFloat(key, defaultValue)
    }

    /**
     * 读取布尔值。
     *
     * @param key 键名
     * @param defaultValue 默认值
     * @return 对应值；不存在时返回默认值
     */
    fun getBoolean(key: String, defaultValue: Boolean=false): Boolean {
        return mKv.decodeBool(key, defaultValue)
    }

    /**
     * 读取字节数组。
     *
     * @param key 键名
     * @param defaultValue 默认值
     * @return 对应值；不存在时返回默认值
     */
    fun getByteArray(key: String, defaultValue: ByteArray?=null): ByteArray? {
        return mKv.decodeBytes(key, defaultValue)
    }

    /**
     * 读取可序列化（Parcelable）对象。
     *
     * @param key 键名
     * @param clz 目标类 Class
     * @return 对应对象；不存在或解析失败时返回 null
     */
    fun <T: Parcelable> getParcelable(key: String, clz: Class<T>): T? {
        return mKv.decodeParcelable(key, clz)
    }
}
