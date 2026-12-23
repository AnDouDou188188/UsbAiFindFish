/*
 *  UVCCamera
 *  library and sample to access to UVC web camera on non-rooted Android device
 *
 * Copyright (c) 2014-2017 saki t_saki@serenegiant.com
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *   You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 *   Unless required by applicable law or agreed to in writing, software
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *   WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *   See the License for the specific language governing permissions and
 *   limitations under the License.
 *
 *  All files in the folder are under this Apache License, Version 2.0.
 *  Files in the libjpeg-turbo, libusb, libuvc, rapidjson folder
 *  may have a different license, see the respective files.
 */

package com.ayf.usb;

import android.annotation.SuppressLint;
import android.annotation.TargetApi;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;import android.os.Build;
import android.os.Handler;
import android.text.TextUtils;
import android.util.SparseArray;

import androidx.annotation.RequiresApi;

import com.ayf.utils.BuildCheck;
import com.ayf.utils.HandlerThreadHandler;
import com.ayf.utils.XLogWrapper;

import java.io.UnsupportedEncodingException;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

public final class USBMonitor {

	public static boolean DEBUG = true;	// TODO set false on production
	private static final String TAG = "USBMonitor";

	private static final String ACTION_USB_PERMISSION_BASE = "com.serenegiant.USB_PERMISSION.";
	private final String ACTION_USB_PERMISSION = ACTION_USB_PERMISSION_BASE + hashCode();

	public static final String ACTION_USB_DEVICE_ATTACHED = "android.hardware.usb.action.USB_DEVICE_ATTACHED";

	/**
	 * openしているUsbControlBlock
	 */
	private final ConcurrentHashMap<UsbDevice, UsbControlBlock> mCtrlBlocks = new ConcurrentHashMap<UsbDevice, UsbControlBlock>();
	private final SparseArray<WeakReference<UsbDevice>> mHasPermissions = new SparseArray<WeakReference<UsbDevice>>();

	/**
	 * openDevice 失败后「强制补授权」的计数表（key=deviceName）。
	 * 系统持久授权存在但 usbfs 节点权限失效时，需要重新走一次授权流程刷新节点；
	 * 但设备确实不存在时必须限次，否则会造成 requestPermission→processConnect→失败 的无限循环。
	 */
	private final ConcurrentHashMap<String, Integer> mReauthCounts = new ConcurrentHashMap<String, Integer>();
	private static final int MAX_REAUTH_COUNT = 2;

	private final WeakReference<Context> mWeakContext;
	private final UsbManager mUsbManager;
	private final OnDeviceConnectListener mOnDeviceConnectListener;
	private PendingIntent mPermissionIntent = null;
	private List<DeviceFilter> mDeviceFilters = new ArrayList<DeviceFilter>();

	// ───────── 设备分类常量（参考鸿蒙 UsbDeviceScanner 与 default_device_filter.xml）─────────
	private static final int USB_CLASS_VIDEO = 14;      // UVC
	private static final int USB_CLASS_COMM = 2;        // CDC 通信控制类（网卡/串口）
	private static final int USB_CLASS_CDC_DATA = 10;   // CDC 数据类（网卡数据口）
	private static final int USB_CLASS_MISC = 239;      // IAD 复合设备

	/** ASIX 系列 USB 网卡芯片厂商（AX88179A / AX88179 / AX88772 等） */
	private static final int VENDOR_ASIX = 0x0B95;

	/**
	 * ★ 是否 USB 网卡 / OTG 扩展坞网口（非摄像头）。
	 *
	 * 识别依据（与 {@code CameraUtils.isUsbNetworkDevice} 一致）：
	 *   1) ASIX 厂商 VID（0x0B95）系列网卡芯片；
	 *   2) CDC 通信控制类（class=2）/ CDC 数据类（class=10）设备或接口。
	 *
	 * 为什么必须在 USBMonitor 层过滤：摄像头与网卡插在同一个扩展坞时，两者都是
	 * USB 设备；若网卡进入设备列表/回放 attach，上层的授权与 openDevice 流程可能
	 * 先拿到网卡，结果摄像头永远打不开画面。
	 */
	public static boolean isNetworkDevice(final UsbDevice device) {
		if (device == null) return false;
		try {
			if (device.getVendorId() == VENDOR_ASIX) return true;
			if (device.getDeviceClass() == USB_CLASS_COMM) return true;
			final int count = device.getInterfaceCount();
			for (int i = 0; i < count; i++) {
				final UsbInterface itf = device.getInterface(i);
				if (itf == null) continue;
				final int cls = itf.getInterfaceClass();
				if (cls == USB_CLASS_COMM || cls == USB_CLASS_CDC_DATA) return true;
			}
		} catch (final Throwable ignore) {
			// 个别机型查询接口信息会抛异常，按“不是网卡”处理，避免误杀摄像头
		}
		return false;
	}

	/**
	 * ★ 是否 UVC 视频类设备（设备类=VIDEO，或 IAD/未声明类的复合设备接口中含 VIDEO）。
	 */
	public static boolean isVideoDevice(final UsbDevice device) {
		if (device == null) return false;
		try {
			if (device.getDeviceClass() == USB_CLASS_VIDEO) return true;
			if (device.getDeviceClass() == USB_CLASS_MISC || device.getDeviceClass() == 0) {
				final int count = device.getInterfaceCount();
				for (int i = 0; i < count; i++) {
					final UsbInterface itf = device.getInterface(i);
					if (itf != null && itf.getInterfaceClass() == USB_CLASS_VIDEO) return true;
				}
			}
		} catch (final Throwable ignore) {
		}
		return false;
	}

	/**
	 * コールバックをワーカースレッドで呼び出すためのハンドラー
	 */
	private final Handler mAsyncHandler;
	private volatile boolean destroyed;
	/**
	 * USB機器の状態変更時のコールバックリスナー
	 */
	public interface OnDeviceConnectListener {
		/**
		 * called when device attached
		 * @param device
		 */
		public void onAttach(UsbDevice device);
		/**
		 * called when device dettach(after onDisconnect)
		 * @param device
		 */
		public void onDetach(UsbDevice device);
		/**
		 * called after device opend
		 * @param device
		 * @param ctrlBlock
		 * @param createNew
		 */
		public void onConnect(UsbDevice device, UsbControlBlock ctrlBlock, boolean createNew);
		/**
		 * called when USB device removed or its power off (this callback is called after device closing)
		 * @param device
		 * @param ctrlBlock
		 */
		public void onDisconnect(UsbDevice device, UsbControlBlock ctrlBlock);
		/**
		 * called when canceled or could not get permission from user
		 * @param device
		 */
		public void onCancel(UsbDevice device);
	}

	public USBMonitor(final Context context, final OnDeviceConnectListener listener) {
		if (DEBUG) XLogWrapper.v(TAG, "USBMonitor:Constructor");
		if (listener == null)
			throw new IllegalArgumentException("OnDeviceConnectListener should not null.");
		mWeakContext = new WeakReference<Context>(context);
		mUsbManager = (UsbManager)context.getSystemService(Context.USB_SERVICE);
		mOnDeviceConnectListener = listener;
		mAsyncHandler = HandlerThreadHandler.createHandler(TAG);
		destroyed = false;
		if (DEBUG) XLogWrapper.v(TAG, "USBMonitor:mUsbManager=" + mUsbManager);
	}

	/**
	 * Release all related resources,
	 * never reuse again
	 */
	public void destroy() {
		if (DEBUG) XLogWrapper.i(TAG, "destroy:");
		unregister();
		if (!destroyed) {
			destroyed = true;
			// モニターしているUSB機器を全てcloseする
			final Set<UsbDevice> keys = mCtrlBlocks.keySet();
			if (keys != null) {
				UsbControlBlock ctrlBlock;
				try {
					for (final UsbDevice key: keys) {
						ctrlBlock = mCtrlBlocks.remove(key);
						if (ctrlBlock != null) {
							ctrlBlock.close();
						}
					}
				} catch (final Exception e) {
					XLogWrapper.e(TAG, "destroy:", e);
				}
			}
			mCtrlBlocks.clear();
			try {
				mAsyncHandler.getLooper().quit();
			} catch (final Exception e) {
				XLogWrapper.e(TAG, "destroy:", e);
			}
		}
	}

	/**
	 * register BroadcastReceiver to monitor USB events
	 * @throws IllegalStateException
	 */
	@SuppressLint({"UnspecifiedImmutableFlag", "WrongConstant"})
	public synchronized void register() throws IllegalStateException {
		if (destroyed) throw new IllegalStateException("already destroyed");
		if (mPermissionIntent == null) {
			if (DEBUG) XLogWrapper.i(TAG, "register:");
			final Context context = mWeakContext.get();
			if (context != null) {
        if (Build.VERSION.SDK_INT >= 34) {
          mPermissionIntent = PendingIntent.getBroadcast(context, 0, new Intent(ACTION_USB_PERMISSION), PendingIntent.FLAG_IMMUTABLE);
        }
				else if (Build.VERSION.SDK_INT >= 31) {
					// avoid acquiring intent data failed in receiver on Android12
					// when using PendingIntent.FLAG_IMMUTABLE
					// because it means Intent can't be modified anywhere -- ayf/20220929
					int PENDING_FLAG_IMMUTABLE = 1<<25;
					mPermissionIntent = PendingIntent.getBroadcast(context, 0, new Intent(ACTION_USB_PERMISSION), PENDING_FLAG_IMMUTABLE);
				} else {
					mPermissionIntent = PendingIntent.getBroadcast(context, 0, new Intent(ACTION_USB_PERMISSION), 0);
				}
				final IntentFilter filter = new IntentFilter(ACTION_USB_PERMISSION);
				// ACTION_USB_DEVICE_ATTACHED never comes on some devices so it should not be added here
				filter.addAction(ACTION_USB_DEVICE_ATTACHED);
				filter.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
				if (Build.VERSION.SDK_INT >= 34) {
					// RECEIVER_NOT_EXPORTED is required on Android 14
					int RECEIVER_NOT_EXPORTED = 4;
					context.registerReceiver(mUsbReceiver, filter, RECEIVER_NOT_EXPORTED);
				} else {
					context.registerReceiver(mUsbReceiver, filter);
				}
			}
			// start connection check
			mDeviceCounts = 0;
			synchronized (mLastDeviceNames) {
				mLastDeviceNames.clear();
			}
			// ★ 冷启动立即回放已插入设备的 attach：旧实现延迟 1000ms 首次检查，
			//   导致 App 启动后约 1 秒才收到 attach →「正在连接 USB 摄像头」推进缓慢
			mAsyncHandler.post(mDeviceCheckRunnable);
		}
	}

	/**
	 * unregister BroadcastReceiver
	 * @throws IllegalStateException
	 */
	public synchronized void unregister() throws IllegalStateException {
		// 接続チェック用Runnableを削除
		mDeviceCounts = 0;
		synchronized (mLastDeviceNames) {
			mLastDeviceNames.clear();
		}
		if (!destroyed) {
			mAsyncHandler.removeCallbacks(mDeviceCheckRunnable);
		}
		if (mPermissionIntent != null) {
//			if (DEBUG) XLogWrapper.i(TAG, "unregister:");
			final Context context = mWeakContext.get();
			try {
				if (context != null) {
					context.unregisterReceiver(mUsbReceiver);
				}
			} catch (final Exception e) {
				XLogWrapper.w(TAG, e);
			}
			mPermissionIntent = null;
		}
	}

	public synchronized boolean isRegistered() {
		return !destroyed && (mPermissionIntent != null);
	}

	/**
	 * set device filter
	 * @param filter
	 * @throws IllegalStateException
	 */
	public void setDeviceFilter(final DeviceFilter filter) throws IllegalStateException {
		if (destroyed) throw new IllegalStateException("already destroyed");
		mDeviceFilters.clear();
		mDeviceFilters.add(filter);
	}

	/**
	 * デバイスフィルターを追加
	 * @param filter
	 * @throws IllegalStateException
	 */
	public void addDeviceFilter(final DeviceFilter filter) throws IllegalStateException {
		if (destroyed) throw new IllegalStateException("already destroyed");
		mDeviceFilters.add(filter);
	}

	/**
	 * デバイスフィルターを削除
	 * @param filter
	 * @throws IllegalStateException
	 */
	public void removeDeviceFilter(final DeviceFilter filter) throws IllegalStateException {
		if (destroyed) throw new IllegalStateException("already destroyed");
		mDeviceFilters.remove(filter);
	}

	/**
	 * set device filters
	 * @param filters
	 * @throws IllegalStateException
	 */
	public void setDeviceFilter(final List<DeviceFilter> filters) throws IllegalStateException {
		if (destroyed) throw new IllegalStateException("already destroyed");
		mDeviceFilters.clear();
		mDeviceFilters.addAll(filters);
	}

	/**
	 * add device filters
	 * @param filters
	 * @throws IllegalStateException
	 */
	public void addDeviceFilter(final List<DeviceFilter> filters) throws IllegalStateException {
		if (destroyed) throw new IllegalStateException("already destroyed");
		mDeviceFilters.addAll(filters);
	}

	/**
	 * remove device filters
	 * @param filters
	 */
	public void removeDeviceFilter(final List<DeviceFilter> filters) throws IllegalStateException {
		if (destroyed) throw new IllegalStateException("already destroyed");
		mDeviceFilters.removeAll(filters);
	}

	/**
	 * return the number of connected USB devices that matched device filter
	 * @return
	 * @throws IllegalStateException
	 */
	public int getDeviceCount() throws IllegalStateException {
		if (destroyed) throw new IllegalStateException("already destroyed");
		return getDeviceList().size();
	}

	/**
	 * return device list, return empty list if no device matched
	 * @return
	 * @throws IllegalStateException
	 */
	public List<UsbDevice> getDeviceList() throws IllegalStateException {
		if (destroyed) throw new IllegalStateException("already destroyed");
		return getDeviceList(mDeviceFilters);
	}

	/**
	 * return device list, return empty list if no device matched
	 * @param filters
	 * @return
	 * @throws IllegalStateException
	 */
	public List<UsbDevice> getDeviceList(final List<DeviceFilter> filters) throws IllegalStateException {
		if (destroyed) throw new IllegalStateException("already destroyed");
		// get detected devices
		final HashMap<String, UsbDevice> deviceList = mUsbManager.getDeviceList();
		final List<UsbDevice> result = new ArrayList<UsbDevice>();
		if (deviceList != null) {
			for (final UsbDevice device: deviceList.values() ) {
				// ★ USB 网卡 / 扩展坞网口一律不进设备列表（否则摄像头经扩展坞接入时会被网卡抢占）
				if (isNetworkDevice(device)) {
					if (DEBUG) XLogWrapper.i(TAG, "skip network device: " + device.getDeviceName());
					continue;
				}
				if ((filters == null) || filters.isEmpty()) {
					result.add(device);
					continue;
				}
				// match devices
				for (final DeviceFilter filter: filters) {
					if (filter == null) continue;
					// ★ 旧实现第二个条件只比对 subclass（filter.mSubclass == device.getDeviceSubclass()），
					//   任何 class 只要 subclass 相同就命中，等于把过滤器退化成万能匹配；
					//   这里要求 class 也必须一致，避免把无关设备带进授权/打开流程。
					final boolean matched = filter.matches(device)
							|| (filter.mSubclass == device.getDeviceSubclass()
								&& filter.mClass == device.getDeviceClass());
					if (matched) {
						// when filter matches
						if (!filter.isExclude) {
							result.add(device);
						}
						break;
					}
				}
			}
		}
		return result;
	}

	/**
	 * return device list, return empty list if no device matched
	 * @param filter
	 * @return
	 * @throws IllegalStateException
	 */
	public List<UsbDevice> getDeviceList(final DeviceFilter filter) throws IllegalStateException {
		if (destroyed) throw new IllegalStateException("already destroyed");
		final HashMap<String, UsbDevice> deviceList = mUsbManager.getDeviceList();
		final List<UsbDevice> result = new ArrayList<UsbDevice>();
		if (deviceList != null) {
			for (final UsbDevice device: deviceList.values() ) {
				if ((filter == null) || (filter.matches(device) && !filter.isExclude)) {
					result.add(device);
				}
			}
		}
		return result;
	}

	/**
	 * get USB device list, without filter
	 * @return
	 * @throws IllegalStateException
	 */
	public Iterator<UsbDevice> getDevices() throws IllegalStateException {
		if (destroyed) throw new IllegalStateException("already destroyed");
		Iterator<UsbDevice> iterator = null;
		final HashMap<String, UsbDevice> list = mUsbManager.getDeviceList();
		if (list != null)
			iterator = list.values().iterator();
		return iterator;
	}

	/**
	 * 从系统实时设备列表中，取出与指定设备对应的「当前」UsbDevice 实例。
	 *
	 * ★ 拔插重连的关键修复点：UsbDevice 只是某一次枚举的快照，其 deviceName
	 *   （/dev/bus/usb/<busnum>/<devnum>）在内核重新枚举后立即失效；而系统对
	 *   (vid,pid,serial) 的持久授权会被缓存，hasPermission 仍返回 true。
	 *   此时直接拿旧对象调 openDevice() 只会返回 null（节点已不存在）。
	 *
	 * 匹配策略：优先 deviceName 完全一致（同一内核节点）；其次 vid/pid 一致
	 * （拔插后 busnum/devnum 通常会变化，但物理设备不变）。
	 *
	 * @param manager UsbManager
	 * @param device  待刷新的设备快照
	 * @return 实时列表中的新实例；找不到（设备已拔出）返回 null
	 */
	private static UsbDevice findLiveDevice(final UsbManager manager, final UsbDevice device) {
		if (manager == null || device == null) return null;
		final HashMap<String, UsbDevice> list;
		try {
			list = manager.getDeviceList();
		} catch (final Exception e) {
			return null;
		}
		if (list == null || list.isEmpty()) return null;
		final String name = device.getDeviceName();
		// ① 同一内核节点：deviceName 完全一致
		if (!TextUtils.isEmpty(name)) {
			for (final UsbDevice d : list.values()) {
				if (name.equals(d.getDeviceName())) return d;
			}
		}
		// ② 同一物理设备：vid/pid 一致（拔插后 busnum/devnum 已变化）
		for (final UsbDevice d : list.values()) {
			if ((d.getVendorId() == device.getVendorId())
					&& (d.getProductId() == device.getProductId())) {
				return d;
			}
		}
		return null;
	}

	/**
	 * output device list to XLogWrapperCat
	 */
	public final void dumpDevices() {
		final HashMap<String, UsbDevice> list = mUsbManager.getDeviceList();
		if (list != null) {
			final Set<String> keys = list.keySet();
			if (keys != null && keys.size() > 0) {
				final StringBuilder sb = new StringBuilder();
				for (final String key: keys) {
					final UsbDevice device = list.get(key);
					final int num_interface = device != null ? device.getInterfaceCount() : 0;
					sb.setLength(0);
					for (int i = 0; i < num_interface; i++) {
						sb.append(String.format(Locale.US, "interface%d:%s", i, device.getInterface(i).toString()));
					}
					XLogWrapper.i(TAG, "key=" + key + ":" + device + ":" + sb.toString());
				}
			} else {
				XLogWrapper.i(TAG, "no device");
			}
		} else {
			XLogWrapper.i(TAG, "no device");
		}
	}

	/**
	 * return whether the specific Usb device has permission
	 * @param device
	 * @return true: 指定したUsbDeviceにパーミッションがある
	 * @throws IllegalStateException
	 */
	public final boolean hasPermission(final UsbDevice device) throws IllegalStateException {
		if (destroyed) {
			XLogWrapper.w(TAG, "hasPermission failed, camera destroyed!");
			return false;
		}
		return updatePermission(device, device != null && mUsbManager.hasPermission(device));
	}

	/**
	 * 内部で保持しているパーミッション状態を更新
	 * @param device
	 * @param hasPermission
	 * @return hasPermission
	 */
	private boolean updatePermission(final UsbDevice device, final boolean hasPermission) {
		// fix api >= 29, permission SecurityException
		try {
			final int deviceKey = getDeviceKey(device, true);
			synchronized (mHasPermissions) {
				if (hasPermission) {
					if (mHasPermissions.get(deviceKey) == null) {
						mHasPermissions.put(deviceKey, new WeakReference<UsbDevice>(device));
					}
				} else {
					mHasPermissions.remove(deviceKey);
				}
			}
		} catch (SecurityException e) {
			XLogWrapper.w("ayf", e.getLocalizedMessage());
		}

		return hasPermission;
	}

	/**
	 * request permission to access to USB device
	 * @param device
	 * @return true if fail to request permission
	 */
	public synchronized boolean requestPermission(final UsbDevice device) {
//		if (DEBUG) XLogWrapper.v(TAG, "requestPermission:device=" + device);
		boolean result = false;
		if (isRegistered()) {
			if (device != null) {
				if (DEBUG) XLogWrapper.i(TAG,"request permission, has permission: " + mUsbManager.hasPermission(device));
				if (mUsbManager.hasPermission(device)) {
					// call onConnect if app already has permission
					processConnect(device);
				} else {
					try {
						// パーミッションがなければ要求する
						if (DEBUG) XLogWrapper.i(TAG, "start request permission...");
						mUsbManager.requestPermission(device, mPermissionIntent);
					} catch (final Exception e) {
						// Android5.1.xのGALAXY系でandroid.permission.sec.MDM_APP_MGMTという意味不明の例外生成するみたい
						XLogWrapper.w(TAG,"request permission failed, e = " + e.getLocalizedMessage() ,e);
						processCancel(device);
						result = true;
					}
				}
			} else {
				if (DEBUG)
					XLogWrapper.w(TAG,"request permission failed, device is null?");
				processCancel(device);
				result = true;
			}
		} else {
			if (DEBUG)
				XLogWrapper.w(TAG,"request permission failed, not registered?");
			processCancel(device);
			result = true;
		}
		return result;
	}

	/**
	 * 指定したUsbDeviceをopenする
	 * @param device
	 * @return
	 * @throws SecurityException パーミッションがなければSecurityExceptionを投げる
	 */
	/**
	 * ★ 查找设备对应的已有控制块。
	 *   mCtrlBlocks 的 key 是传入时的设备快照，而 UsbControlBlock 内部会刷新成系统实时
	 *   枚举的实例（拔插后 deviceName 会变），两者可能不是同一个对象；这里除直接 get 外
	 *   再按 deviceName 回退匹配（key 或块内目标设备任意一边匹配即可）。
	 */
	private UsbControlBlock findCtrlBlock(final UsbDevice device) {
		if (device == null) return null;
		final UsbControlBlock direct = mCtrlBlocks.get(device);
		if (direct != null) return direct;
		final String name = device.getDeviceName();
		if (!TextUtils.isEmpty(name)) {
			for (final java.util.Map.Entry<UsbDevice, UsbControlBlock> e : mCtrlBlocks.entrySet()) {
				final UsbDevice key = e.getKey();
				final UsbControlBlock b = e.getValue();
				if ((key != null && name.equals(key.getDeviceName()))
						|| (b != null && name.equals(b.getDeviceName()))) {
					return b;
				}
			}
		}
		return null;
	}

	/**
	 * ★ 按值移除控制块（修复 key 不匹配导致的陈旧块泄漏）。
	 */
	private synchronized void removeCtrlBlockValue(final UsbControlBlock block) {
		if (block == null) return;
		final java.util.Iterator<java.util.Map.Entry<UsbDevice, UsbControlBlock>> it =
				mCtrlBlocks.entrySet().iterator();
		while (it.hasNext()) {
			final java.util.Map.Entry<UsbDevice, UsbControlBlock> e = it.next();
			if (e.getValue() == block) {
				it.remove();
			}
		}
	}

	/**
	 * ★ 移除并关闭某设备对应的全部控制块（键/值双匹配）。
	 */
	private void removeCtrlBlocksForDevice(final UsbDevice device) {
		if (device == null) return;
		final List<UsbControlBlock> removed = new ArrayList<UsbControlBlock>();
		final String name = device.getDeviceName();
		final java.util.Iterator<java.util.Map.Entry<UsbDevice, UsbControlBlock>> it =
				mCtrlBlocks.entrySet().iterator();
		while (it.hasNext()) {
			final java.util.Map.Entry<UsbDevice, UsbControlBlock> e = it.next();
			final UsbDevice key = e.getKey();
			final UsbControlBlock b = e.getValue();
			final boolean match = (key != null && key.equals(device))
					|| (!TextUtils.isEmpty(name) && ((key != null && name.equals(key.getDeviceName()))
						|| (b != null && name.equals(b.getDeviceName()))));
			if (match) {
				it.remove();
				if (b != null) removed.add(b);
			}
		}
		for (final UsbControlBlock b : removed) {
			try {
				b.close();
			} catch (final Throwable ignore) {
			}
		}
	}

	/**
	 * ★ 清理系统中已不存在的设备对应的陈旧控制块（补偿丢失的 DETACHED 广播）。
	 *   用未过滤的 UsbManager.getDeviceList() 判断存活，避免设备过滤器导致误关；
	 *   查询异常时直接跳过本轮，避免误清洗。
	 */
	private void cleanupStaleCtrlBlocks() {
		if (mCtrlBlocks.isEmpty()) return;
		final HashMap<String, UsbDevice> all;
		try {
			all = mUsbManager.getDeviceList();
		} catch (final Exception e) {
			return;
		}
		if (all == null) return;
		final Set<String> liveNames = new java.util.HashSet<String>();
		for (final UsbDevice d : all.values()) {
			if (d != null && !TextUtils.isEmpty(d.getDeviceName())) {
				liveNames.add(d.getDeviceName());
			}
		}
		final List<UsbControlBlock> stale = new ArrayList<UsbControlBlock>();
		for (final java.util.Map.Entry<UsbDevice, UsbControlBlock> e : mCtrlBlocks.entrySet()) {
			final UsbDevice key = e.getKey();
			final UsbControlBlock b = e.getValue();
			final String keyName = key != null ? key.getDeviceName() : null;
			final String blockName = b != null ? b.getDeviceName() : null;
			final boolean keyAlive = !TextUtils.isEmpty(keyName) && liveNames.contains(keyName);
			final boolean blockAlive = !TextUtils.isEmpty(blockName) && liveNames.contains(blockName);
			if (!keyAlive && !blockAlive) {
				stale.add(b);
			}
		}
		for (final UsbControlBlock b : stale) {
			if (b != null) {
				XLogWrapper.w(TAG, "cleanupStaleCtrlBlocks: remove stale block " + b.getDeviceName());
				removeCtrlBlockValue(b);
				try {
					b.close();
				} catch (final Throwable ignore) {
				}
			}
		}
	}

	public UsbControlBlock openDevice(final UsbDevice device) throws SecurityException {
		if (hasPermission(device)) {
			UsbControlBlock result = findCtrlBlock(device);
			// ★ 陈旧块检测：连接已关闭，或块内设备节点已被重新枚举（与实时设备名不一致）时丢弃重建
			if (result != null) {
				final UsbDevice blockDev = result.getDevice();
				final UsbDevice live = findLiveDevice(mUsbManager, device);
				final boolean stale = result.getConnection() == null
						|| (blockDev != null && live != null
							&& !live.getDeviceName().equals(blockDev.getDeviceName()));
				if (stale) {
					removeCtrlBlockValue(result);
					try {
						result.close();
					} catch (final Throwable ignore) {
					}
					result = null;
				}
			}
			if (result == null) {
				result = new UsbControlBlock(USBMonitor.this, device);    // この中でopenDeviceする
				mCtrlBlocks.put(device, result);
			}
			return result;
		} else {
			throw new SecurityException("has no permission");
		}
	}

	/**
	 * BroadcastReceiver for USB permission
	 */
	private final BroadcastReceiver mUsbReceiver = new BroadcastReceiver() {

		@Override
		public void onReceive(final Context context, final Intent intent) {
			if (destroyed) return;
			final String action = intent.getAction();
			if (ACTION_USB_PERMISSION.equals(action)) {
				// when received the result of requesting USB permission
				synchronized (USBMonitor.this) {
					final UsbDevice device = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
					if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) {
						if (device != null) {
							// get permission, call onConnect
							if (DEBUG)
								XLogWrapper.w(TAG, "get permission success in mUsbReceiver");
							processConnect(device);
						}
					} else {
						// failed to get permission
						if (DEBUG)
							XLogWrapper.w(TAG, "get permission failed in mUsbReceiver");
						processCancel(device);
					}
				}
			} else if (UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(action)) {
				final UsbDevice device = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
				// ★ USB 网卡 / 扩展坞网口（如 AX88179A）不进入附件流程，避免抢占摄像头的授权与打开
				if (isNetworkDevice(device)) {
					if (DEBUG) XLogWrapper.i(TAG, "ignore network device on attach: " + (device != null ? device.getDeviceName() : "null"));
					return;
				}
				updatePermission(device, hasPermission(device));
				processAttach(device);
			} else if (UsbManager.ACTION_USB_DEVICE_DETACHED.equals(action)) {
				// when device removed
				final UsbDevice device = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
				if (device != null) {
					// ★ 修复陈旧块泄漏：key 是快照、UsbControlBlock 内部会刷新成实时实例，
					//   直接 remove(device) 经常删不掉 → 旧块永久残留 → 重插被当作「已连接」跳过
					removeCtrlBlocksForDevice(device);
					mDeviceCounts = 0;
					// ★ 拔出广播到达时同步移除节点记录，保证同一节点重插时集合比较能识别为「新节点」
					synchronized (mLastDeviceNames) {
						mLastDeviceNames.remove(String.valueOf(device.getDeviceName()));
					}
					processDettach(device);
				}
			}
		}
	};

	/** number of connected & detected devices */
	private volatile int mDeviceCounts = 0;
	/** ★ 上一轮轮询看到的设备节点名集合（用于识别「同数量但换了/重插了设备」） */
	private final Set<String> mLastDeviceNames = new HashSet<String>();
	/**
	 * periodically check connected devices and if it changed, call onAttach
	 */
	private final Runnable mDeviceCheckRunnable = new Runnable() {
		@Override
		public void run() {
			if (destroyed) return;
			// ★ 补偿丢失的拔出广播：清理系统中已不存在的设备对应的陈旧控制块，
			//   否则旧块永久残留 → 重插被当作「已连接」跳过 → 插上没反应、无法出画面
			cleanupStaleCtrlBlocks();
			final List<UsbDevice> devices = getDeviceList();
			final int n = devices.size();
			final int hasPermissionCounts;
			final int m;
			synchronized (mHasPermissions) {
				hasPermissionCounts = mHasPermissions.size();
				mHasPermissions.clear();
				for (final UsbDevice device: devices) {
					hasPermission(device);
				}
				m = mHasPermissions.size();
			}
			// ★ 修复拔插丢广播后 onAttach 永不触发：旧实现只在条件成立的分支里更新
			//   mDeviceCounts。若拔出广播丢失导致 mDeviceCounts 残留旧值，重插后设备数
			//   与旧值相同（且权限数未增加）时条件永不成立。现在每轮都同步设备数，
			//   同时比较设备节点名集合：出现新节点即视为新接入，用 shouldAttach 单独决定本轮是否回放 onAttach。
			boolean hasNewNode = false;
			final Set<String> currentNames = new HashSet<String>();
			for (int i = 0; i < n; i++) {
				final String dn = String.valueOf(devices.get(i).getDeviceName());
				currentNames.add(dn);
			}
			synchronized (mLastDeviceNames) {
				for (final String dn : currentNames) {
					if (!mLastDeviceNames.contains(dn)) {
						hasNewNode = true;
						break;
					}
				}
				mLastDeviceNames.clear();
				mLastDeviceNames.addAll(currentNames);
			}
			final boolean shouldAttach = (n > mDeviceCounts) || (m > hasPermissionCounts) || hasNewNode;
			mDeviceCounts = n;
			if (shouldAttach) {
				if (mOnDeviceConnectListener != null) {
					for (int i = 0; i < n; i++) {
						final UsbDevice device = devices.get(i);
						// ★ 修复 USB 重复连接：已建立连接的设备不再回放 attach 事件，
						//   避免轮询/权限变化对其重复 requestPermission → processConnect → 二次 open
						//   （同一设备二次 UVCCamera.open 会抢占 streaming 接口，native 报 err=-99）
						if (isNetworkDevice(device)) {
							continue;
						}
						if (findCtrlBlock(device) != null) {
							continue;
						}
						mAsyncHandler.post(new Runnable() {
							@Override
							public void run() {
								mOnDeviceConnectListener.onAttach(device);
							}
						});
					}
				}
			}
			mAsyncHandler.postDelayed(this, 2000);	// confirm every 2 seconds
		}
	};

	/**
	 * open specific USB device
	 * @param device UsbDevice
	 */
	private void processConnect(final UsbDevice device) {
		if (destroyed) return;
		// ★ USB 网卡等非摄像头设备：不建立连接，避免无效控制块阻塞后续摄像头打开
		if (isNetworkDevice(device)) {
			if (DEBUG) XLogWrapper.i(TAG, "ignore network device on connect: " + (device != null ? device.getDeviceName() : "null"));
			return;
		}
		updatePermission(device, true);
		mAsyncHandler.post(() -> {
			if (DEBUG) XLogWrapper.v(TAG, "processConnect:device=" + device.getDeviceName());
			UsbControlBlock ctrlBlock;
			final boolean createNew;
			ctrlBlock = findCtrlBlock(device);
			if (ctrlBlock != null && ctrlBlock.getConnection() == null) {
				// ★ 陈旧已关闭块：移除重建。旧实现命中旧块走 createNew=false，
				//   回调 onConnect 拿到的却是已关闭的块，打开必败
				removeCtrlBlockValue(ctrlBlock);
				try {
					ctrlBlock.close();
				} catch (final Throwable ignore) {
				}
				ctrlBlock = null;
			}
			if (ctrlBlock == null) {
				ctrlBlock = new UsbControlBlock(USBMonitor.this, device);
				mCtrlBlocks.put(device, ctrlBlock);
				createNew = true;
			} else {
				createNew = false;
			}
			if (mOnDeviceConnectListener != null) {
				if (ctrlBlock.getConnection() == null) {
					XLogWrapper.e(TAG, "processConnect: Open device failed");
					// ★ 修复：打开失败时移除无效连接，避免后续轮询/重试把它当作“已连接”而永久跳过
					removeCtrlBlockValue(ctrlBlock);
					ctrlBlock.close();
					// ★ 修复“插上不弹授权但一直打不开”：hasPermission=true 却 openDevice()=null，
					//   通常是系统持久授权与 usbfs 节点实际权限不一致（锁屏/息屏时插入、异常拔出后
					//   内核重建节点、上一次连接未彻底释放等）。此时主动再走一次系统授权流程：
					//   UsbService 会重新 grantDevicePermission（对 /dev/bus/usb/xxx/yyy 重新 chmod）
					//   并回调授权广播，广播回来后 processConnect 会用刷新后的节点再试一次。
					//   限次 MAX_REAUTH_COUNT，设备确实不在时不会变成无限循环死磕。
					final String key = String.valueOf(device.getDeviceName());
					final Integer countObj = mReauthCounts.get(key);
					final int count = countObj != null ? countObj : 0;
					boolean reauth = false;
					final UsbDevice live = findLiveDevice(mUsbManager, device);
					if ((count < MAX_REAUTH_COUNT) && (live != null) && (mPermissionIntent != null)) {
						try {
							XLogWrapper.w(TAG, "processConnect: re-request permission to refresh usbfs node, retry=" + (count + 1));
							mUsbManager.requestPermission(live, mPermissionIntent);
							mReauthCounts.put(key, count + 1);
							reauth = true;
						} catch (final Exception e) {
							XLogWrapper.w(TAG, "processConnect: re-request permission failed", e);
						}
					}
					if (!reauth) {
						mReauthCounts.remove(key);
					}
					mOnDeviceConnectListener.onCancel(device);
					return;
				}
				// 打开成功：清除补授权计数，下次拔插重新获得补授权机会
				mReauthCounts.remove(String.valueOf(device.getDeviceName()));
				mOnDeviceConnectListener.onConnect(device, ctrlBlock, createNew);
			}
		});
	}

	private void processCancel(final UsbDevice device) {
		if (destroyed) return;
		if (DEBUG) XLogWrapper.v(TAG, "processCancel:");
		updatePermission(device, false);
		if (mOnDeviceConnectListener != null) {
			mAsyncHandler.post(new Runnable() {
				@Override
				public void run() {
					mOnDeviceConnectListener.onCancel(device);
				}
			});
		}
	}

	private void processAttach(final UsbDevice device) {
		if (destroyed) return;
		// ★ 修复：部分机型会重复投递 ATTACHED 广播，已连接设备直接忽略
		if ((device != null) && findCtrlBlock(device) != null) return;
		if (DEBUG) XLogWrapper.v(TAG, "processAttach:");
		if (mOnDeviceConnectListener != null) {
			mAsyncHandler.post(new Runnable() {
				@Override
				public void run() {
					mOnDeviceConnectListener.onAttach(device);
				}
			});
		}
	}

	private void processDettach(final UsbDevice device) {
		if (destroyed) return;
		if (DEBUG) XLogWrapper.v(TAG, "processDettach:");
		if (mOnDeviceConnectListener != null) {
			mAsyncHandler.post(new Runnable() {
				@Override
				public void run() {
					mOnDeviceConnectListener.onDetach(device);
				}
			});
		}
	}

	/**
	 * USB機器毎の設定保存用にデバイスキー名を生成する。
	 * ベンダーID, プロダクトID, デバイスクラス, デバイスサブクラス, デバイスプロトコルから生成
	 * 同種の製品だと同じキー名になるので注意
	 * @param device nullなら空文字列を返す
	 * @return
	 */
	public static final String getDeviceKeyName(final UsbDevice device) {
		return getDeviceKeyName(device, null, false);
	}

	/**
	 * USB機器毎の設定保存用にデバイスキー名を生成する。
	 * useNewAPI=falseで同種の製品だと同じデバイスキーになるので注意
	 * @param device
	 * @param useNewAPI
	 * @return
	 */
	public static final String getDeviceKeyName(final UsbDevice device, final boolean useNewAPI) {
		return getDeviceKeyName(device, null, useNewAPI);
	}
	/**
	 * USB機器毎の設定保存用にデバイスキー名を生成する。この機器名をHashMapのキーにする
	 * UsbDeviceがopenしている時のみ有効
	 * ベンダーID, プロダクトID, デバイスクラス, デバイスサブクラス, デバイスプロトコルから生成
	 * serialがnullや空文字でなければserialを含めたデバイスキー名を生成する
	 * useNewAPI=trueでAPIレベルを満たしていればマニュファクチャ名, バージョン, コンフィギュレーションカウントも使う
	 * @param device nullなら空文字列を返す
	 * @param serial	UsbDeviceConnection#getSerialで取得したシリアル番号を渡す, nullでuseNewAPI=trueでAPI>=21なら内部で取得
	 * @param useNewAPI API>=21またはAPI>=23のみで使用可能なメソッドも使用する(ただし機器によってはnullが返ってくるので有効かどうかは機器による)
	 * @return
	 */
	@SuppressLint("NewApi")
	public static final String getDeviceKeyName(final UsbDevice device, final String serial, final boolean useNewAPI) {
		if (device == null) return "";
		final StringBuilder sb = new StringBuilder();
		sb.append(device.getVendorId());			sb.append("#");	// API >= 12
		sb.append(device.getProductId());			sb.append("#");	// API >= 12
		sb.append(device.getDeviceClass());			sb.append("#");	// API >= 12
		sb.append(device.getDeviceSubclass());		sb.append("#");	// API >= 12
		sb.append(device.getDeviceProtocol());						// API >= 12
		if (!TextUtils.isEmpty(serial)) {
			sb.append("#");	sb.append(serial);
		}
		if (useNewAPI && BuildCheck.isAndroid5()) {
			sb.append("#");
			if (TextUtils.isEmpty(serial)) {
				try { sb.append(device.getSerialNumber());	sb.append("#");	} // API >= 21 & targetSdkVersion has to be <= 28
				catch(SecurityException ignore) {}
			}
			sb.append(device.getManufacturerName());	sb.append("#");	// API >= 21
			sb.append(device.getConfigurationCount());	sb.append("#");	// API >= 21
			if (BuildCheck.isMarshmallow()) {
				sb.append(device.getVersion());			sb.append("#");	// API >= 23
			}
		}
//		if (DEBUG) XLogWrapper.v(TAG, "getDeviceKeyName:" + sb.toString());
		return sb.toString();
	}

	/**
	 * デバイスキーを整数として取得
	 * getDeviceKeyNameで得られる文字列のhasCodeを取得
	 * ベンダーID, プロダクトID, デバイスクラス, デバイスサブクラス, デバイスプロトコルから生成
	 * 同種の製品だと同じデバイスキーになるので注意
	 * @param device nullなら0を返す
	 * @return
	 */
	public static final int getDeviceKey(final UsbDevice device) {
		return device != null ? getDeviceKeyName(device, null, false).hashCode() : 0;
	}

	/**
	 * デバイスキーを整数として取得
	 * getDeviceKeyNameで得られる文字列のhasCodeを取得
	 * useNewAPI=falseで同種の製品だと同じデバイスキーになるので注意
	 * @param device
	 * @param useNewAPI
	 * @return
	 */
	public static final int getDeviceKey(final UsbDevice device, final boolean useNewAPI) {
		return device != null ? getDeviceKeyName(device, null, useNewAPI).hashCode() : 0;
	}

	/**
	 * デバイスキーを整数として取得
	 * getDeviceKeyNameで得られる文字列のhasCodeを取得
	 * serialがnullでuseNewAPI=falseで同種の製品だと同じデバイスキーになるので注意
	 * @param device nullなら0を返す
	 * @param serial UsbDeviceConnection#getSerialで取得したシリアル番号を渡す, nullでuseNewAPI=trueでAPI>=21なら内部で取得
	 * @param useNewAPI API>=21またはAPI>=23のみで使用可能なメソッドも使用する(ただし機器によってはnullが返ってくるので有効かどうかは機器による)
	 * @return
	 */
	public static final int getDeviceKey(final UsbDevice device, final String serial, final boolean useNewAPI) {
		return device != null ? getDeviceKeyName(device, serial, useNewAPI).hashCode() : 0;
	}

	public static class UsbDeviceInfo {
		public String usb_version;
		public String manufacturer;
		public String product;
		public String version;
		public String serial;

		private void clear() {
			usb_version = manufacturer = product = version = serial = null;
		}

		@Override
		public String toString() {
			return String.format("UsbDevice:usb_version=%s,manufacturer=%s,product=%s,version=%s,serial=%s",
				usb_version != null ? usb_version : "",
				manufacturer != null ? manufacturer : "",
				product != null ? product : "",
				version != null ? version : "",
				serial != null ? serial : "");
		}
	}

	private static final int USB_DIR_OUT = 0;
	private static final int USB_DIR_IN = 0x80;
	private static final int USB_TYPE_MASK = (0x03 << 5);
	private static final int USB_TYPE_STANDARD = (0x00 << 5);
	private static final int USB_TYPE_CLASS = (0x01 << 5);
	private static final int USB_TYPE_VENDOR = (0x02 << 5);
	private static final int USB_TYPE_RESERVED = (0x03 << 5);
	private static final int USB_RECIP_MASK = 0x1f;
	private static final int USB_RECIP_DEVICE = 0x00;
	private static final int USB_RECIP_INTERFACE = 0x01;
	private static final int USB_RECIP_ENDPOINT = 0x02;
	private static final int USB_RECIP_OTHER = 0x03;
	private static final int USB_RECIP_PORT = 0x04;
	private static final int USB_RECIP_RPIPE = 0x05;
	private static final int USB_REQ_GET_STATUS = 0x00;
	private static final int USB_REQ_CLEAR_FEATURE = 0x01;
	private static final int USB_REQ_SET_FEATURE = 0x03;
	private static final int USB_REQ_SET_ADDRESS = 0x05;
	private static final int USB_REQ_GET_DESCRIPTOR = 0x06;
	private static final int USB_REQ_SET_DESCRIPTOR = 0x07;
	private static final int USB_REQ_GET_CONFIGURATION = 0x08;
	private static final int USB_REQ_SET_CONFIGURATION = 0x09;
	private static final int USB_REQ_GET_INTERFACE = 0x0A;
	private static final int USB_REQ_SET_INTERFACE = 0x0B;
	private static final int USB_REQ_SYNCH_FRAME = 0x0C;
	private static final int USB_REQ_SET_SEL = 0x30;
	private static final int USB_REQ_SET_ISOCH_DELAY = 0x31;
	private static final int USB_REQ_SET_ENCRYPTION = 0x0D;
	private static final int USB_REQ_GET_ENCRYPTION = 0x0E;
	private static final int USB_REQ_RPIPE_ABORT = 0x0E;
	private static final int USB_REQ_SET_HANDSHAKE = 0x0F;
	private static final int USB_REQ_RPIPE_RESET = 0x0F;
	private static final int USB_REQ_GET_HANDSHAKE = 0x10;
	private static final int USB_REQ_SET_CONNECTION = 0x11;
	private static final int USB_REQ_SET_SECURITY_DATA = 0x12;
	private static final int USB_REQ_GET_SECURITY_DATA = 0x13;
	private static final int USB_REQ_SET_WUSB_DATA = 0x14;
	private static final int USB_REQ_LOOPBACK_DATA_WRITE = 0x15;
	private static final int USB_REQ_LOOPBACK_DATA_READ = 0x16;
	private static final int USB_REQ_SET_INTERFACE_DS = 0x17;

	private static final int USB_REQ_STANDARD_DEVICE_SET = (USB_DIR_OUT | USB_TYPE_STANDARD | USB_RECIP_DEVICE);		// 0x10
	private static final int USB_REQ_STANDARD_DEVICE_GET = (USB_DIR_IN | USB_TYPE_STANDARD | USB_RECIP_DEVICE);			// 0x90
	private static final int USB_REQ_STANDARD_INTERFACE_SET = (USB_DIR_OUT | USB_TYPE_STANDARD | USB_RECIP_INTERFACE);	// 0x11
	private static final int USB_REQ_STANDARD_INTERFACE_GET = (USB_DIR_IN | USB_TYPE_STANDARD | USB_RECIP_INTERFACE);	// 0x91
	private static final int USB_REQ_STANDARD_ENDPOINT_SET = (USB_DIR_OUT | USB_TYPE_STANDARD | USB_RECIP_ENDPOINT);	// 0x12
	private static final int USB_REQ_STANDARD_ENDPOINT_GET = (USB_DIR_IN | USB_TYPE_STANDARD | USB_RECIP_ENDPOINT);		// 0x92

	private static final int USB_REQ_CS_DEVICE_SET  = (USB_DIR_OUT | USB_TYPE_CLASS | USB_RECIP_DEVICE);				// 0x20
	private static final int USB_REQ_CS_DEVICE_GET = (USB_DIR_IN | USB_TYPE_CLASS | USB_RECIP_DEVICE);					// 0xa0
	private static final int USB_REQ_CS_INTERFACE_SET = (USB_DIR_OUT | USB_TYPE_CLASS | USB_RECIP_INTERFACE);			// 0x21
	private static final int USB_REQ_CS_INTERFACE_GET = (USB_DIR_IN | USB_TYPE_CLASS | USB_RECIP_INTERFACE);			// 0xa1
	private static final int USB_REQ_CS_ENDPOINT_SET = (USB_DIR_OUT | USB_TYPE_CLASS | USB_RECIP_ENDPOINT);				// 0x22
	private static final int USB_REQ_CS_ENDPOINT_GET = (USB_DIR_IN | USB_TYPE_CLASS | USB_RECIP_ENDPOINT);				// 0xa2

	private static final int USB_REQ_VENDER_DEVICE_SET = (USB_DIR_OUT | USB_TYPE_CLASS | USB_RECIP_DEVICE);				// 0x40
	private static final int USB_REQ_VENDER_DEVICE_GET = (USB_DIR_IN | USB_TYPE_CLASS | USB_RECIP_DEVICE);				// 0xc0
	private static final int USB_REQ_VENDER_INTERFACE_SET = (USB_DIR_OUT | USB_TYPE_CLASS | USB_RECIP_INTERFACE);		// 0x41
	private static final int USB_REQ_VENDER_INTERFACE_GET = (USB_DIR_IN | USB_TYPE_CLASS | USB_RECIP_INTERFACE);		// 0xc1
	private static final int USB_REQ_VENDER_ENDPOINT_SET = (USB_DIR_OUT | USB_TYPE_CLASS | USB_RECIP_ENDPOINT);			// 0x42
	private static final int USB_REQ_VENDER_ENDPOINT_GET = (USB_DIR_IN | USB_TYPE_CLASS | USB_RECIP_ENDPOINT);			// 0xc2

	private static final int USB_DT_DEVICE = 0x01;
	private static final int USB_DT_CONFIG = 0x02;
	private static final int USB_DT_STRING = 0x03;
	private static final int USB_DT_INTERFACE = 0x04;
	private static final int USB_DT_ENDPOINT = 0x05;
	private static final int USB_DT_DEVICE_QUALIFIER = 0x06;
	private static final int USB_DT_OTHER_SPEED_CONFIG = 0x07;
	private static final int USB_DT_INTERFACE_POWER = 0x08;
	private static final int USB_DT_OTG = 0x09;
	private static final int USB_DT_DEBUG = 0x0a;
	private static final int USB_DT_INTERFACE_ASSOCIATION = 0x0b;
	private static final int USB_DT_SECURITY = 0x0c;
	private static final int USB_DT_KEY = 0x0d;
	private static final int USB_DT_ENCRYPTION_TYPE = 0x0e;
	private static final int USB_DT_BOS = 0x0f;
	private static final int USB_DT_DEVICE_CAPABILITY = 0x10;
	private static final int USB_DT_WIRELESS_ENDPOINT_COMP = 0x11;
	private static final int USB_DT_WIRE_ADAPTER = 0x21;
	private static final int USB_DT_RPIPE = 0x22;
	private static final int USB_DT_CS_RADIO_CONTROL = 0x23;
	private static final int USB_DT_PIPE_USAGE = 0x24;
	private static final int USB_DT_SS_ENDPOINT_COMP = 0x30;
	private static final int USB_DT_CS_DEVICE = (USB_TYPE_CLASS | USB_DT_DEVICE);
	private static final int USB_DT_CS_CONFIG = (USB_TYPE_CLASS | USB_DT_CONFIG);
	private static final int USB_DT_CS_STRING = (USB_TYPE_CLASS | USB_DT_STRING);
	private static final int USB_DT_CS_INTERFACE = (USB_TYPE_CLASS | USB_DT_INTERFACE);
	private static final int USB_DT_CS_ENDPOINT = (USB_TYPE_CLASS | USB_DT_ENDPOINT);
	private static final int USB_DT_DEVICE_SIZE = 18;

	/**
	 * 指定したIDのStringディスクリプタから文字列を取得する。取得できなければnull
	 * @param connection
	 * @param id
	 * @param languageCount
	 * @param languages
	 * @return
	 */
	private static String getString(final UsbDeviceConnection connection, final int id, final int languageCount, final byte[] languages) {
		final byte[] work = new byte[256];
		String result = null;
		for (int i = 1; i <= languageCount; i++) {
			int ret = connection.controlTransfer(
				USB_REQ_STANDARD_DEVICE_GET, // USB_DIR_IN | USB_TYPE_STANDARD | USB_RECIP_DEVICE
				USB_REQ_GET_DESCRIPTOR,
				(USB_DT_STRING << 8) | id, languages[i], work, 256, 0);
			if ((ret > 2) && (work[0] == ret) && (work[1] == USB_DT_STRING)) {
				// skip first two bytes(bLength & bDescriptorType), and copy the rest to the string
				try {
					result = new String(work, 2, ret - 2, "UTF-16LE");
					if (!"Љ".equals(result)) {	// 変なゴミが返ってくる時がある
						break;
					} else {
						result = null;
					}
				} catch (final UnsupportedEncodingException e) {
					// ignore
				}
			}
		}
		return result;
	}

	/**
	 * ベンダー名・製品名・バージョン・シリアルを取得する
	 * @param device
	 * @return
	 */
	public UsbDeviceInfo getDeviceInfo(final UsbDevice device) {
		return updateDeviceInfo(mUsbManager, device, null);
	}

	/**
	 * ベンダー名・製品名・バージョン・シリアルを取得する
	 * #updateDeviceInfo(final UsbManager, final UsbDevice, final UsbDeviceInfo)のヘルパーメソッド
	 * @param context
	 * @param device
	 * @return
	 */
	public static UsbDeviceInfo getDeviceInfo(final Context context, final UsbDevice device) {
		return updateDeviceInfo((UsbManager)context.getSystemService(Context.USB_SERVICE), device, new UsbDeviceInfo());
	}

	/**
	 * ベンダー名・製品名・バージョン・シリアルを取得する
	 * @param manager
	 * @param device
	 * @param _info
	 * @return
	 */
	@TargetApi(Build.VERSION_CODES.M)
	public static UsbDeviceInfo updateDeviceInfo(final UsbManager manager, final UsbDevice device, final UsbDeviceInfo _info) {
		final UsbDeviceInfo info = _info != null ? _info : new UsbDeviceInfo();
		info.clear();

		if (device != null) {
			if (BuildCheck.isLollipop()) {
				info.manufacturer = device.getManufacturerName();
				info.product = device.getProductName();
				info.serial = device.getSerialNumber();
			}
			if (BuildCheck.isMarshmallow()) {
				info.usb_version = device.getVersion();
			}
			if ((manager != null) && manager.hasPermission(device)) {
				final UsbDeviceConnection connection = manager.openDevice(device);
				if(connection == null) {
					return null;
				}
				final byte[] desc = connection.getRawDescriptors();

				if (TextUtils.isEmpty(info.usb_version)) {
					info.usb_version = String.format("%x.%02x", ((int)desc[3] & 0xff), ((int)desc[2] & 0xff));
				}
				if (TextUtils.isEmpty(info.version)) {
					info.version = String.format("%x.%02x", ((int)desc[13] & 0xff), ((int)desc[12] & 0xff));
				}
				if (TextUtils.isEmpty(info.serial)) {
					info.serial = connection.getSerial();
				}

				final byte[] languages = new byte[256];
				int languageCount = 0;
				// controlTransfer(int requestType, int request, int value, int index, byte[] buffer, int length, int timeout)
				try {
					int result = connection.controlTransfer(
						USB_REQ_STANDARD_DEVICE_GET, // USB_DIR_IN | USB_TYPE_STANDARD | USB_RECIP_DEVICE
	    				USB_REQ_GET_DESCRIPTOR,
	    				(USB_DT_STRING << 8) | 0, 0, languages, 256, 0);
					if (result > 0) {
	        			languageCount = (result - 2) / 2;
					}
					if (languageCount > 0) {
						if (TextUtils.isEmpty(info.manufacturer)) {
							info.manufacturer = getString(connection, desc[14], languageCount, languages);
						}
						if (TextUtils.isEmpty(info.product)) {
							info.product = getString(connection, desc[15], languageCount, languages);
						}
						if (TextUtils.isEmpty(info.serial)) {
							info.serial = getString(connection, desc[16], languageCount, languages);
						}
					}
				} finally {
					connection.close();
				}
			}
			if (TextUtils.isEmpty(info.manufacturer)) {
				info.manufacturer = USBVendorId.vendorName(device.getVendorId());
			}
			if (TextUtils.isEmpty(info.manufacturer)) {
				info.manufacturer = String.format("%04x", device.getVendorId());
			}
			if (TextUtils.isEmpty(info.product)) {
				info.product = String.format("%04x", device.getProductId());
			}
		}
		return info;
	}

	/**
	 * control class
	 * never reuse the instance when it closed
	 */
	public static final class UsbControlBlock implements Cloneable {
		private final WeakReference<USBMonitor> mWeakMonitor;
		private final WeakReference<UsbDevice> mWeakDevice;
		protected UsbDeviceConnection mConnection;
		protected final UsbDeviceInfo mInfo;
		private final int mBusNum;
		private final int mDevNum;
		private final SparseArray<SparseArray<UsbInterface>> mInterfaces = new SparseArray<SparseArray<UsbInterface>>();

		/**
		 * this class needs permission to access USB device before constructing
		 * @param monitor
		 * @param device
		 */
		private UsbControlBlock(final USBMonitor monitor, final UsbDevice device) {
			if (DEBUG) XLogWrapper.i(TAG, "UsbControlBlock:constructor");
			mWeakMonitor = new WeakReference<USBMonitor>(monitor);
			// ★ 拔插修复：先把传入的设备快照刷新成系统实时枚举的实例。
			//   拔插后内核会重新分配 busnum/devnum，旧对象的 deviceName 已失效，
			//   openDevice() 只会返回 null；而持久授权被系统缓存，hasPermission 仍为 true，
			//   表现为"插上不弹授权、但一直打不开"。
			UsbDevice target = device;
			final UsbDevice live = findLiveDevice(monitor.mUsbManager, device);
			if ((live != null) && !live.getDeviceName().equals(device.getDeviceName())) {
				XLogWrapper.i(TAG, "UsbControlBlock: refresh stale device "
						+ device.getDeviceName() + " -> " + live.getDeviceName());
				target = live;
			}
			mWeakDevice = new WeakReference<UsbDevice>(target);
			mConnection = monitor.mUsbManager.openDevice(target);
			// ★ 拔插/切源后内核仍在释放上一会话的 streaming 接口时，openDevice 会短暂返回 null。
			//   旧实现只重试 1 次（500ms），设备重枚举稍慢时仍会失败，
			//   日志表现为「add attach 广播 → openDevice failed → could not connect
			//   → Open device failed，必须重新插拔才能用」。
			//   这里最多重试 3 次（累计约 1.6 秒），每次重试前都刷新成系统实时枚举的实例；
			//   拔插瞬间系统枚举表可能刚更新完毕，旧对象已失效。
			for (int attempt = 1; mConnection == null && attempt <= 3; attempt++) {
				XLogWrapper.w(TAG, "openDevice failed in UsbControlBlock11, retry " + attempt + "/3");
				try {
					Thread.sleep(400);
				} catch (InterruptedException e) {
					e.printStackTrace();
				}
				final UsbDevice liveRetry = findLiveDevice(monitor.mUsbManager, target);
				if (liveRetry != null) target = liveRetry;
				mConnection = monitor.mUsbManager.openDevice(target);
			}
			mInfo = updateDeviceInfo(monitor.mUsbManager, target, null);
			final String name = target.getDeviceName();
			final String[] v = !TextUtils.isEmpty(name) ? name.split("/") : null;
			int busnum = 0;
			int devnum = 0;
			if (v != null) {
				busnum = Integer.parseInt(v[v.length-2]);
				devnum = Integer.parseInt(v[v.length-1]);
			}
			mBusNum = busnum;
			mDevNum = devnum;
			if (DEBUG) {
				if (mConnection != null) {
					final int desc = mConnection.getFileDescriptor();
					final byte[] rawDesc = mConnection.getRawDescriptors();
					XLogWrapper.i(TAG, String.format(Locale.US, "name=%s,desc=%d,busnum=%d,devnum=%d,rawDesc=", name, desc, busnum, devnum));
				} else {
					XLogWrapper.e(TAG, "could not connect to device(mConnection=null) " + name);
				}
			}
		}

		/**
		 * copy constructor
		 * @param src
		 * @throws IllegalStateException
		 */
		private UsbControlBlock(final UsbControlBlock src) throws IllegalStateException {
			final USBMonitor monitor = src.getUSBMonitor();
			final UsbDevice device = src.getDevice();
			if (device == null) {
				throw new IllegalStateException("device may already be removed");
			}
			mConnection = monitor.mUsbManager.openDevice(device);
			if (mConnection == null) {
				XLogWrapper.w(TAG, "openDevice failed in UsbControlBlock, wait and try again");
				try {
					Thread.sleep(500);
				} catch (InterruptedException e) {
					e.printStackTrace();
				}
				mConnection = monitor.mUsbManager.openDevice(device);
				if (mConnection == null) {
					throw new IllegalStateException("openDevice failed. device may already be removed or have no permission, dev = " + device);
				}
			}
			mInfo = updateDeviceInfo(monitor.mUsbManager, device, null);
			mWeakMonitor = new WeakReference<USBMonitor>(monitor);
			mWeakDevice = new WeakReference<UsbDevice>(device);
			mBusNum = src.mBusNum;
			mDevNum = src.mDevNum;
			// FIXME USBMonitor.mCtrlBlocksに追加する(今はHashMapなので追加すると置き換わってしまうのでだめ, ListかHashMapにListをぶら下げる?)
		}

		/**
		 * duplicate by clone
		 * need permission
		 * USBMonitor never handle cloned UsbControlBlock, you should release it after using it.
		 * @return
		 * @throws CloneNotSupportedException
		 */
		@Override
		public UsbControlBlock clone() throws CloneNotSupportedException {
			final UsbControlBlock ctrlblock;
			try {
				ctrlblock = new UsbControlBlock(this);
			} catch (final IllegalStateException e) {
				throw new CloneNotSupportedException(e.getMessage());
			}
			return ctrlblock;
		}

		public USBMonitor getUSBMonitor() {
			return mWeakMonitor.get();
		}

		public final UsbDevice getDevice() {
			return mWeakDevice.get();
		}

		/**
		 * get device name
		 * @return
		 */
		public String getDeviceName() {
			final UsbDevice device = mWeakDevice.get();
			return device != null ? device.getDeviceName() : "";
		}

		/**
		 * get device id
		 * @return
		 */
		public int getDeviceId() {
			final UsbDevice device = mWeakDevice.get();
			return device != null ? device.getDeviceId() : 0;
		}

		/**
		 * get device key string
		 * @return same value if the devices has same vendor id, product id, device class, device subclass and device protocol
		 */
		public String getDeviceKeyName() {
			return USBMonitor.getDeviceKeyName(mWeakDevice.get());
		}

		/**
		 * get device key string
		 * @param useNewAPI if true, try to use serial number
		 * @return
		 * @throws IllegalStateException
		 */
		public String getDeviceKeyName(final boolean useNewAPI) throws IllegalStateException {
			if (useNewAPI) checkConnection();
			return USBMonitor.getDeviceKeyName(mWeakDevice.get(), mInfo.serial, useNewAPI);
		}

		/**
		 * get device key
		 * @return
		 * @throws IllegalStateException
		 */
		public int getDeviceKey() throws IllegalStateException {
			checkConnection();
			return USBMonitor.getDeviceKey(mWeakDevice.get());
		}

		/**
		 * get device key
		 * @param useNewAPI if true, try to use serial number
		 * @return
		 * @throws IllegalStateException
		 */
		public int getDeviceKey(final boolean useNewAPI) throws IllegalStateException {
			if (useNewAPI) checkConnection();
			return USBMonitor.getDeviceKey(mWeakDevice.get(), mInfo.serial, useNewAPI);
		}

		/**
		 * get device key string
		 * if device has serial number, use it
		 * @return
		 */
		public String getDeviceKeyNameWithSerial() {
			return USBMonitor.getDeviceKeyName(mWeakDevice.get(), mInfo.serial, false);
		}

		/**
		 * get device key
		 * if device has serial number, use it
		 * @return
		 */
		public int getDeviceKeyWithSerial() {
			return getDeviceKeyNameWithSerial().hashCode();
		}

		/**
		 * get UsbDeviceConnection
		 * @return
		 */
		public synchronized UsbDeviceConnection getConnection() {
			return mConnection;
		}

		/**
		 * get file descriptor to access USB device
		 * @return
		 * @throws IllegalStateException
		 */
		public synchronized int getFileDescriptor() throws IllegalStateException {
			checkConnection();
			return mConnection.getFileDescriptor();
		}

		/**
		 * get raw descriptor for the USB device
		 * @return
		 * @throws IllegalStateException
		 */
		public synchronized byte[] getRawDescriptors() throws IllegalStateException {
			checkConnection();
			return mConnection.getRawDescriptors();
		}

		/**
		 * get vendor id
		 * @return
		 */
		public int getVenderId() {
			final UsbDevice device = mWeakDevice.get();
			return device != null ? device.getVendorId() : 0;
		}

		/**
		 * get product id
		 * @return
		 */
		public int getProductId() {
			final UsbDevice device = mWeakDevice.get();
			return device != null ? device.getProductId() : 0;
		}

		/**
		 * get version string of USB
		 * @return
		 */
		public String getUsbVersion() {
			return mInfo.usb_version;
		}

		/**
		 * get manufacture
		 * @return
		 */
		public String getManufacture() {
			return mInfo.manufacturer;
		}

		/**
		 * get product name
		 * @return
		 */
		public String getProductName() {
			return mInfo.product;
		}

		/**
		 * get version
		 * @return
		 */
		public String getVersion() {
			return mInfo.version;
		}

		/**
		 * get serial number
		 * @return
		 */
		public String getSerial() {
			return mInfo.serial;
		}

		public int getBusNum() {
			return mBusNum;
		}

		public int getDevNum() {
			return mDevNum;
		}

		/**
		 * get interface
		 * @param interface_id
		 * @throws IllegalStateException
		 */
		public synchronized UsbInterface getInterface(final int interface_id) throws IllegalStateException {
			return getInterface(interface_id, 0);
		}

		/**
		 * get interface
		 * @param interface_id
		 * @param altsetting
		 * @return
		 * @throws IllegalStateException
		 */
		@RequiresApi(api = Build.VERSION_CODES.LOLLIPOP)
		public synchronized UsbInterface getInterface(final int interface_id, final int altsetting) throws IllegalStateException {
			checkConnection();
			SparseArray<UsbInterface> intfs = mInterfaces.get(interface_id);
			if (intfs == null) {
				intfs = new SparseArray<UsbInterface>();
				mInterfaces.put(interface_id, intfs);
			}
			UsbInterface intf = intfs.get(altsetting);
			if (intf == null) {
				final UsbDevice device = mWeakDevice.get();
				final int n = device.getInterfaceCount();
				for (int i = 0; i < n; i++) {
					final UsbInterface temp = device.getInterface(i);
					if ((temp.getId() == interface_id) && (temp.getAlternateSetting() == altsetting)) {
						intf = temp;
						break;
					}
				}
				if (intf != null) {
					intfs.append(altsetting, intf);
				}
			}
			return intf;
		}

		/**
		 * open specific interface
		 * @param intf
		 */
		public synchronized void claimInterface(final UsbInterface intf) {
			claimInterface(intf, true);
		}

		public synchronized void claimInterface(final UsbInterface intf, final boolean force) {
			checkConnection();
			mConnection.claimInterface(intf, force);
		}

		/**
		 * close interface
		 * @param intf
		 * @throws IllegalStateException
		 */
		public synchronized void releaseInterface(final UsbInterface intf) throws IllegalStateException {
			checkConnection();
			final SparseArray<UsbInterface> intfs = mInterfaces.get(intf.getId());
			if (intfs != null) {
				final int index = intfs.indexOfValue(intf);
				intfs.removeAt(index);
				if (intfs.size() == 0) {
					mInterfaces.remove(intf.getId());
				}
			}
			mConnection.releaseInterface(intf);
		}

		/**
		 * Close device
		 * This also close interfaces if they are opened in Java side
		 */
		public synchronized void close() {
			if (DEBUG) XLogWrapper.i(TAG, "UsbControlBlock#close:");

			if (mConnection != null) {
				final int n = mInterfaces.size();
				for (int i = 0; i < n; i++) {
					final SparseArray<UsbInterface> intfs = mInterfaces.valueAt(i);
					if (intfs != null) {
						final int m = intfs.size();
						for (int j = 0; j < m; j++) {
							final UsbInterface intf = intfs.valueAt(j);
							mConnection.releaseInterface(intf);
						}
						intfs.clear();
					}
				}
				mInterfaces.clear();
				mConnection.close();
				mConnection = null;
				final USBMonitor monitor = mWeakMonitor.get();
				if (monitor != null) {
					if (monitor.mOnDeviceConnectListener != null) {
						monitor.mOnDeviceConnectListener.onDisconnect(mWeakDevice.get(), UsbControlBlock.this);
					}
					// ★ 按值移除：key 可能与被刷新后的设备快照不一致，旧实现 remove(getDevice()) 删不掉
					monitor.removeCtrlBlockValue(UsbControlBlock.this);
				}
			}
		}

		@Override
		public boolean equals(final Object o) {
			if (o == null) return false;
			if (o instanceof UsbControlBlock) {
				final UsbDevice device = ((UsbControlBlock) o).getDevice();
				return device == null ? mWeakDevice.get() == null
						: device.equals(mWeakDevice.get());
			} else if (o instanceof UsbDevice) {
				return o.equals(mWeakDevice.get());
			}
			return super.equals(o);
		}

//		@Override
//		protected void finalize() throws Throwable {
///			close();
//			super.finalize();
//		}

		private synchronized void checkConnection() throws IllegalStateException {
			if (mConnection == null) {
				throw new IllegalStateException("already closed");
			}
		}
	}

}
