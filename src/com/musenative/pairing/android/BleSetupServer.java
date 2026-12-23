package com.musenative.pairing.android;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattServer;
import android.bluetooth.BluetoothGattServerCallback;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.AdvertiseCallback;
import android.bluetooth.le.AdvertiseData;
import android.bluetooth.le.AdvertiseSettings;
import android.bluetooth.le.BluetoothLeAdvertiser;
import android.content.Context;
import android.os.ParcelUuid;
import android.util.Log;

import com.musenative.pairing.ChunkFraming;
import com.musenative.pairing.SetupServer;

import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.List;
import java.util.Timer;
import java.util.TimerTask;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * Android GATT peripheral for Muse Gadget setup: the counterpart of the Python client's BlueZ server
 * ({@code linux/src/musegadget/ble_server.py}). It advertises the setup service and exposes two
 * characteristics: RX (the phone writes commands) and TX (the device notifies responses).
 *
 * Needs, on API 30: {@code android.permission.BLUETOOTH} and {@code android.permission.BLUETOOTH_ADMIN}
 * (both install-time). No location permission: this never scans. On API 31+ it would instead need the
 * runtime permissions BLUETOOTH_ADVERTISE and BLUETOOTH_CONNECT.
 *
 * {@link #sendPackets} paces notifications and blocks: never call it on the main thread.
 */
@SuppressWarnings({"deprecation", "MissingPermission"})
public final class BleSetupServer implements SetupServer {
    private static final String TAG = "BleSetupServer";

    public static final UUID SERVICE_UUID = UUID.fromString("7fdd3d1c-38ea-46cf-8b46-314ecf5f240c");
    public static final UUID RX_UUID = UUID.fromString("4d593029-28a2-4a6e-a1f0-3c2d5e8f9b01");
    public static final UUID TX_UUID = UUID.fromString("d75dc4ca-7b2b-4e9c-8f0a-1d2e3f4a5b6c");
    /** Client Characteristic Configuration. BlueZ adds it for a notify characteristic; Android does not. */
    public static final UUID CCCD_UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");
    /**
     * Manufacturer data the apps read as the device's flags: company 0xFFFF (unassigned) and one byte,
     * 0x00 as the Python client sends (bit 0 "set up" clear, bit 1 "Bluetooth gadget" clear).
     */
    public static final int PAIRED_FLAG_COMPANY_ID = 0xFFFF;

    private static final long NOTIFY_WAIT_MS = 1000;
    private static final long READY_WAIT_MS = 5000;

    private final Context context;
    private final Object lock = new Object();
    private final Object sendLock = new Object();
    private final Semaphore notifySent = new Semaphore(0);
    private final Timer timer = new Timer("ble-setup-timer", true);

    private Callbacks callbacks;
    private BluetoothAdapter adapter;
    private BluetoothLeAdvertiser advertiser;
    private BluetoothGattServer gattServer;
    private BluetoothGattCharacteristic tx;
    private String savedName;
    private boolean nameChanged;
    private boolean opened;

    private BluetoothDevice device;       // the one setup client
    private int mtu = ChunkFraming.DEFAULT_ATT_MTU;
    private boolean notifying;
    private byte[] txValue = new byte[0];
    private ByteArrayOutputStream prepared;   // a queued (long) write in progress
    private CountDownLatch serviceAdded;
    private volatile int serviceStatus = -1;

    public BleSetupServer(Context context) {
        this.context = context.getApplicationContext();
    }

    // ---- SetupTransport ----------------------------------------------------------------------

    @Override public int mtu() {
        synchronized (lock) {
            return mtu;
        }
    }

    @Override public void sendPackets(List<byte[]> packets) {
        synchronized (sendLock) {
            for (int i = 0; i < packets.size(); i++) {
                if (i > 0) sleep(ChunkFraming.CHUNK_STAGGER_MS);
                byte[] packet = packets.get(i);
                BluetoothGattServer server;
                BluetoothDevice target;
                boolean subscribed;
                synchronized (lock) {
                    txValue = packet;
                    server = gattServer;
                    target = device;
                    subscribed = notifying;
                }
                if (server == null || target == null || !subscribed || tx == null) continue;
                notifySent.drainPermits();
                tx.setValue(packet);
                boolean queued;
                try {
                    queued = server.notifyCharacteristicChanged(target, tx, false);
                } catch (RuntimeException e) {
                    Log.w(TAG, "notify failed: " + e.getClass().getSimpleName());
                    queued = false;
                }
                if (queued) {
                    try {
                        // The stack takes one notification at a time: wait for it to leave.
                        notifySent.tryAcquire(NOTIFY_WAIT_MS, TimeUnit.MILLISECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
            }
        }
    }

    @Override public void disconnect(long delayMs) {
        timer.schedule(new TimerTask() {
            @Override public void run() { disconnectNow(); }
        }, Math.max(0, delayMs));
    }

    private void disconnectNow() {
        BluetoothGattServer server;
        BluetoothDevice target;
        synchronized (lock) {
            server = gattServer;
            target = device;
        }
        if (server == null || target == null) return;
        try {
            server.cancelConnection(target);
        } catch (RuntimeException e) {
            Log.w(TAG, "disconnect failed: " + e.getClass().getSimpleName());
        }
    }

    // ---- Lifecycle ---------------------------------------------------------------------------

    @Override public void open(String localName, Callbacks cb) throws UnavailableException {
        synchronized (lock) {
            if (opened) throw new UnavailableException("Bluetooth setup is already open.");
            callbacks = cb;
        }
        BluetoothManager manager = (BluetoothManager) context.getSystemService(Context.BLUETOOTH_SERVICE);
        BluetoothAdapter a = manager == null ? null : manager.getAdapter();
        if (a == null) throw new UnavailableException("No Bluetooth adapter found; pairing needs Bluetooth LE.");
        try {
            if (!a.isEnabled()) {
                a.enable();   // as the Python client powers its adapter on
                long deadline = System.currentTimeMillis() + READY_WAIT_MS;
                while (!a.isEnabled() && System.currentTimeMillis() < deadline) sleep(100);
            }
            if (!a.isEnabled()) throw new UnavailableException("Bluetooth is turned off: turn it on and pair again.");

            // The phone reads the GAP name as well as the advertised one; both are the adapter's name.
            String before = a.getName();
            if (!localName.equals(before)) {
                a.setName(localName);
                long deadline = System.currentTimeMillis() + 2000;
                while (!localName.equals(a.getName()) && System.currentTimeMillis() < deadline) sleep(50);
            }
            BluetoothLeAdvertiser adv = a.getBluetoothLeAdvertiser();
            if (adv == null) {
                if (!localName.equals(before) && before != null) a.setName(before);
                throw new UnavailableException("This device's Bluetooth can't advertise (no LE peripheral mode).");
            }
            BluetoothGattServer server = manager.openGattServer(context, gattCallback);
            if (server == null) {
                if (!localName.equals(before) && before != null) a.setName(before);
                throw new UnavailableException("Bluetooth didn't open a GATT server.");
            }

            BluetoothGattService service =
                    new BluetoothGattService(SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY);
            // BlueZ flags: RX ["write", "write-without-response"], TX ["read", "notify"].
            BluetoothGattCharacteristic rx = new BluetoothGattCharacteristic(
                    RX_UUID,
                    BluetoothGattCharacteristic.PROPERTY_WRITE | BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
                    BluetoothGattCharacteristic.PERMISSION_WRITE);
            BluetoothGattCharacteristic txChar = new BluetoothGattCharacteristic(
                    TX_UUID,
                    BluetoothGattCharacteristic.PROPERTY_READ | BluetoothGattCharacteristic.PROPERTY_NOTIFY,
                    BluetoothGattCharacteristic.PERMISSION_READ);
            txChar.addDescriptor(new BluetoothGattDescriptor(
                    CCCD_UUID, BluetoothGattDescriptor.PERMISSION_READ | BluetoothGattDescriptor.PERMISSION_WRITE));
            service.addCharacteristic(rx);
            service.addCharacteristic(txChar);

            CountDownLatch added = new CountDownLatch(1);
            synchronized (lock) {
                adapter = a;
                advertiser = adv;
                gattServer = server;
                tx = txChar;
                savedName = before;
                nameChanged = !localName.equals(before);
                serviceAdded = added;
                opened = true;
            }
            boolean ok = server.addService(service);
            try {
                ok = ok && added.await(READY_WAIT_MS, TimeUnit.MILLISECONDS) && serviceStatus == BluetoothGatt.GATT_SUCCESS;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                ok = false;
            }
            if (!ok) {
                close();
                throw new UnavailableException("Bluetooth didn't register the setup service.");
            }

            AdvertiseSettings settings = new AdvertiseSettings.Builder()
                    .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
                    .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
                    .setConnectable(true)
                    .setTimeout(0)
                    .build();
            // Flags (3 bytes) + the 128-bit service UUID (18) + manufacturer data FF FF 00 (5) = 26 of 31
            // bytes, so the name ("MuseGadgetXXXXXX", 18 bytes) goes in the scan response, as on the ESP32.
            AdvertiseData data = new AdvertiseData.Builder()
                    .setIncludeDeviceName(false)
                    .setIncludeTxPowerLevel(false)
                    .addServiceUuid(new ParcelUuid(SERVICE_UUID))
                    .addManufacturerData(PAIRED_FLAG_COMPANY_ID, new byte[] {0})
                    .build();
            AdvertiseData scanResponse = new AdvertiseData.Builder()
                    .setIncludeDeviceName(true)
                    .setIncludeTxPowerLevel(false)
                    .build();
            adv.startAdvertising(settings, data, scanResponse, advertiseCallback);
        } catch (SecurityException e) {
            close();
            throw new UnavailableException("The app lacks the Bluetooth permissions (BLUETOOTH, BLUETOOTH_ADMIN).");
        }
    }

    @Override public void close() {
        BluetoothGattServer server;
        BluetoothLeAdvertiser adv;
        BluetoothDevice target;
        BluetoothAdapter a;
        String restore;
        synchronized (lock) {
            if (!opened) return;
            opened = false;
            server = gattServer;
            adv = advertiser;
            target = device;
            a = adapter;
            restore = nameChanged ? savedName : null;
            gattServer = null;
            advertiser = null;
            device = null;
            tx = null;
            notifying = false;
            prepared = null;
            mtu = ChunkFraming.DEFAULT_ATT_MTU;
        }
        try {
            if (adv != null) adv.stopAdvertising(advertiseCallback);
        } catch (RuntimeException e) {
            Log.w(TAG, "stopAdvertising failed: " + e.getClass().getSimpleName());
        }
        try {
            if (server != null) {
                if (target != null) server.cancelConnection(target);
                server.clearServices();
                server.close();
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "closing the GATT server failed: " + e.getClass().getSimpleName());
        }
        try {
            if (a != null && restore != null) a.setName(restore);
        } catch (RuntimeException e) {
            Log.w(TAG, "could not restore the adapter name");
        }
    }

    // ---- Android callbacks (binder threads) --------------------------------------------------

    private final AdvertiseCallback advertiseCallback = new AdvertiseCallback() {
        @Override public void onStartSuccess(AdvertiseSettings settingsInEffect) {
            Log.i(TAG, "advertising the setup service");
        }

        @Override public void onStartFailure(int errorCode) {
            Log.e(TAG, "advertising failed: " + errorCode);
            Callbacks cb;
            synchronized (lock) {
                cb = opened ? callbacks : null;
            }
            if (cb != null) cb.onFailure("Bluetooth advertising failed (error " + errorCode + ").");
        }
    };

    private final BluetoothGattServerCallback gattCallback = new BluetoothGattServerCallback() {
        @Override public void onServiceAdded(int status, BluetoothGattService service) {
            serviceStatus = status;
            CountDownLatch latch;
            synchronized (lock) {
                latch = serviceAdded;
            }
            if (latch != null) latch.countDown();
        }

        @Override public void onConnectionStateChange(BluetoothDevice remote, int status, int newState) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                BluetoothGattServer server;
                boolean ours;
                synchronized (lock) {
                    server = gattServer;
                    ours = device == null || device.equals(remote);
                    if (ours) {
                        device = remote;
                        mtu = ChunkFraming.DEFAULT_ATT_MTU;
                        notifying = false;
                        prepared = null;
                    }
                }
                Log.i(TAG, "setup client connected");
                if (server == null) return;
                try {
                    if (ours) {
                        // Marks the link as one this app uses: without it Android may not honour
                        // cancelConnection() for a connection the phone opened.
                        server.connect(remote, false);
                    } else {
                        server.cancelConnection(remote);   // one setup client at a time
                    }
                } catch (RuntimeException e) {
                    Log.w(TAG, "connection bookkeeping failed: " + e.getClass().getSimpleName());
                }
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                Callbacks cb = null;
                synchronized (lock) {
                    if (device != null && device.equals(remote)) {
                        device = null;
                        mtu = ChunkFraming.DEFAULT_ATT_MTU;
                        notifying = false;
                        prepared = null;
                        cb = callbacks;
                    }
                }
                Log.i(TAG, "setup client disconnected");
                notifySent.release();   // a sender waiting on the dropped link moves on
                if (cb != null) cb.onDisconnect();
            }
        }

        @Override public void onMtuChanged(BluetoothDevice remote, int newMtu) {
            synchronized (lock) {
                if (device != null && device.equals(remote)) mtu = newMtu;
            }
            Log.i(TAG, "ATT MTU " + newMtu);
        }

        @Override public void onCharacteristicWriteRequest(BluetoothDevice remote, int requestId,
                                                           BluetoothGattCharacteristic characteristic,
                                                           boolean preparedWrite, boolean responseNeeded,
                                                           int offset, byte[] value) {
            int result = BluetoothGatt.GATT_SUCCESS;
            byte[] deliver = null;
            Callbacks cb;
            BluetoothGattServer server;
            synchronized (lock) {
                server = gattServer;
                cb = callbacks;
                if (device == null) device = remote;
                if (!RX_UUID.equals(characteristic.getUuid())) {
                    result = BluetoothGatt.GATT_WRITE_NOT_PERMITTED;
                } else if (!remote.equals(device)) {
                    result = BluetoothGatt.GATT_WRITE_NOT_PERMITTED;
                } else if (value == null) {
                    result = BluetoothGatt.GATT_INVALID_ATTRIBUTE_LENGTH;
                } else if (preparedWrite) {
                    if (prepared == null) prepared = new ByteArrayOutputStream();
                    if (offset != prepared.size() || offset + value.length > ChunkFraming.MAX_MESSAGE_BYTES) {
                        prepared = null;
                        result = BluetoothGatt.GATT_INVALID_OFFSET;
                    } else {
                        prepared.write(value, 0, value.length);
                    }
                } else if (offset != 0) {
                    result = BluetoothGatt.GATT_INVALID_OFFSET;
                } else {
                    deliver = value;
                }
            }
            if (responseNeeded && server != null) {
                try {
                    server.sendResponse(remote, requestId, result, offset, value);
                } catch (RuntimeException e) {
                    Log.w(TAG, "write response failed: " + e.getClass().getSimpleName());
                }
            }
            if (deliver != null && cb != null) cb.onWrite(deliver);
        }

        @Override public void onExecuteWrite(BluetoothDevice remote, int requestId, boolean execute) {
            byte[] deliver = null;
            Callbacks cb;
            BluetoothGattServer server;
            synchronized (lock) {
                server = gattServer;
                cb = callbacks;
                if (execute && prepared != null && remote.equals(device)) deliver = prepared.toByteArray();
                prepared = null;
            }
            if (server != null) {
                try {
                    server.sendResponse(remote, requestId, BluetoothGatt.GATT_SUCCESS, 0, null);
                } catch (RuntimeException e) {
                    Log.w(TAG, "execute response failed: " + e.getClass().getSimpleName());
                }
            }
            if (deliver != null && cb != null) cb.onWrite(deliver);
        }

        @Override public void onCharacteristicReadRequest(BluetoothDevice remote, int requestId, int offset,
                                                          BluetoothGattCharacteristic characteristic) {
            BluetoothGattServer server;
            byte[] value;
            synchronized (lock) {
                server = gattServer;
                value = txValue;
            }
            if (server == null) return;
            try {
                if (!TX_UUID.equals(characteristic.getUuid())) {
                    server.sendResponse(remote, requestId, BluetoothGatt.GATT_READ_NOT_PERMITTED, offset, null);
                } else if (offset > value.length) {
                    server.sendResponse(remote, requestId, BluetoothGatt.GATT_INVALID_OFFSET, offset, null);
                } else {
                    server.sendResponse(remote, requestId, BluetoothGatt.GATT_SUCCESS, offset,
                            Arrays.copyOfRange(value, offset, value.length));
                }
            } catch (RuntimeException e) {
                Log.w(TAG, "read response failed: " + e.getClass().getSimpleName());
            }
        }

        @Override public void onDescriptorWriteRequest(BluetoothDevice remote, int requestId,
                                                       BluetoothGattDescriptor descriptor, boolean preparedWrite,
                                                       boolean responseNeeded, int offset, byte[] value) {
            int result = BluetoothGatt.GATT_SUCCESS;
            BluetoothGattServer server;
            synchronized (lock) {
                server = gattServer;
                if (!CCCD_UUID.equals(descriptor.getUuid()) || value == null || value.length != 2) {
                    result = BluetoothGatt.GATT_WRITE_NOT_PERMITTED;
                } else {
                    if (device == null) device = remote;
                    if (remote.equals(device)) {
                        notifying = (value[0] & 0x01) != 0;   // bit 0: notifications
                    }
                }
            }
            if (responseNeeded && server != null) {
                try {
                    server.sendResponse(remote, requestId, result, offset, value);
                } catch (RuntimeException e) {
                    Log.w(TAG, "descriptor response failed: " + e.getClass().getSimpleName());
                }
            }
        }

        @Override public void onDescriptorReadRequest(BluetoothDevice remote, int requestId, int offset,
                                                      BluetoothGattDescriptor descriptor) {
            BluetoothGattServer server;
            boolean on;
            synchronized (lock) {
                server = gattServer;
                on = notifying && remote.equals(device);
            }
            if (server == null) return;
            byte[] value = on ? BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    : BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE;
            try {
                server.sendResponse(remote, requestId, BluetoothGatt.GATT_SUCCESS, 0, value);
            } catch (RuntimeException e) {
                Log.w(TAG, "descriptor response failed: " + e.getClass().getSimpleName());
            }
        }

        @Override public void onNotificationSent(BluetoothDevice remote, int status) {
            notifySent.release();
        }
    };

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
