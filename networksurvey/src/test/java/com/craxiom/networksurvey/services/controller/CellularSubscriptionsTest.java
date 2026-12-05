package com.craxiom.networksurvey.services.controller;

import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.robolectric.Shadows.shadowOf;

import android.Manifest;
import android.app.Application;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.telephony.CellInfo;
import android.telephony.PhoneStateListener;
import android.telephony.ServiceState;
import android.telephony.SubscriptionInfo;
import android.telephony.SubscriptionManager;
import android.telephony.TelephonyManager;

import com.craxiom.networksurvey.services.NetworkSurveyService;
import com.craxiom.networksurvey.services.SurveyRecordProcessor;
import com.craxiom.networksurvey.util.DiagJournal;

import org.json.JSONObject;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowSubscriptionManager;
import org.robolectric.util.ReflectionHelpers;

import java.time.Duration;
import java.io.File;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = {30, 31, 33}, application = Application.class)
public class CellularSubscriptionsTest
{
    @Test
    public void measurementDiagnosticsKeepMissingValuesAndDoNotExposeIdentities() throws Exception
    {
        android.telephony.CellInfoNr cell = mock(android.telephony.CellInfoNr.class);
        android.telephony.CellSignalStrengthNr signal = mock(android.telephony.CellSignalStrengthNr.class);
        when(cell.getCellSignalStrength()).thenReturn(signal);
        when(cell.isRegistered()).thenReturn(true);
        when(cell.getTimeStamp()).thenReturn(1_000_000_000L);
        when(signal.getSsRsrp()).thenReturn(-95);
        when(signal.getSsRsrq()).thenReturn(-12);
        when(signal.getSsSinr()).thenReturn(CellInfo.UNAVAILABLE);
        when(signal.getCsiRsrp()).thenReturn(CellInfo.UNAVAILABLE);
        JSONObject row = CellularController.androidMeasurementSnapshot(List.of(cell), 1_500L).getJSONObject(0);
        assertEquals("NR", row.getString("rat"));
        assertEquals(-95, row.getInt("rsrp"));
        assertEquals(-12, row.getInt("rsrq"));
        assertTrue(row.isNull("sinr"));
        assertTrue(row.isNull("csi_rsrp"));
        assertEquals(500L, row.getLong("age_ms"));
        assertFalse(row.has("nci"));
        assertFalse(row.has("tac"));
        verify(cell, never()).getCellIdentity();
        assertEquals(12, CellularController.androidMeasurementSnapshot(
                Collections.nCopies(50, cell), 1_500L).length());
    }

    private CellularController controller;
    private SurveyRecordProcessor processor;
    private ExecutorService executor;
    private ShadowSubscriptionManager subscriptions;

    private SubscriptionInfo subscription(int slot, int id)
    {
        SubscriptionInfo info = mock(SubscriptionInfo.class);
        when(info.getSimSlotIndex()).thenReturn(slot);
        when(info.getSubscriptionId()).thenReturn(id);
        return info;
    }

    @Before
    public void setUp()
    {
        Application app = RuntimeEnvironment.getApplication();
        DiagJournal.INSTANCE.flush(app);
        File journalDirectory = new File(app.getFilesDir(), "diag");
        journalDirectory.mkdirs();
        ReflectionHelpers.setStaticField(DiagJournal.class, "directory", journalDirectory);
        shadowOf(app).grantPermissions(Manifest.permission.READ_PHONE_STATE);
        shadowOf(app.getPackageManager()).setSystemFeature(PackageManager.FEATURE_TELEPHONY, true);
        NetworkSurveyService service = Robolectric.buildService(NetworkSurveyService.class).get();
        subscriptions = shadowOf(service.getSystemService(SubscriptionManager.class));
        subscriptions.setActiveSubscriptionInfoList(List.of(subscription(0, 11), subscription(1, 22)));
        TelephonyManager base = service.getSystemService(TelephonyManager.class);
        for (int id : new int[]{11, 12, 13, 22, 99})
        {
            TelephonyManager manager = mock(TelephonyManager.class);
            when(manager.getNetworkOperatorName()).thenReturn("");
            when(manager.getNetworkOperator()).thenReturn("");
            when(manager.getSimOperatorName()).thenReturn("");
            when(manager.getSimOperator()).thenReturn("");
            shadowOf(base).setTelephonyManagerForSubscriptionId(id, manager);
        }
        executor = Executors.newSingleThreadExecutor();
        processor = mock(SurveyRecordProcessor.class);
        controller = new CellularController(service, executor, Looper.getMainLooper(),
                new Handler(Looper.getMainLooper()), processor);
        controller.initialize();
    }

    @After
    public void tearDown()
    {
        if (controller != null) controller.onDestroy();
        if (executor != null) executor.shutdownNow();
    }

    private void settle()
    {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(400));
    }

    private int generation()
    {
        return ((AtomicInteger) ReflectionHelpers.getField(controller, "subscriptionGeneration")).get();
    }

    @Test
    public void changesAreDebouncedAndUnchangedTopologyDoesNotRebuild()
    {
        int initial = generation();
        subscriptions.setActiveSubscriptionInfoList(List.of(subscription(1, 22), subscription(0, 11)));
        settle();
        assertEquals(initial, generation());
        subscriptions.setActiveSubscriptionInfoList(List.of(subscription(0, 12), subscription(1, 22)));
        subscriptions.setActiveSubscriptionInfoList(List.of(subscription(0, 13), subscription(1, 22)));
        assertEquals(initial, generation());
        settle();
        assertEquals(initial + 1, generation());
        assertEquals(13, controller.getActiveSubscriptionInfoList().get(0).getSubscriptionId());
    }

    @Test
    public void queuedOldCallbacksAreRejectedEvenWhenSubscriptionIdIsReused()
    {
        Map<Integer, CellInfoCallbackWrapper> callbacks = ReflectionHelpers.getField(controller, "cellInfoCallbackMap");
        CellInfoCallbackWrapper old = callbacks.get(11);
        controller.initializeCellularScanningResources();
        old.onCellInfo(Collections.emptyList());
        verifyNoInteractions(processor);
        callbacks.get(11).onCellInfo(Collections.emptyList());
        verify(processor).onCellInfoUpdate(eq(Collections.emptyList()), any(), eq(11), any(), any());
    }

    @Test
    public void pendingServiceStateRegistrationIsRebuiltAndStopCannotResurrectIt()
    {
        controller.startPhoneStateListener();
        subscriptions.setActiveSubscriptionInfoList(List.of(subscription(0, 13), subscription(1, 22)));
        controller.initializeCellularScanningResources();
        settle();
        Map<Integer, ?> listeners = ReflectionHelpers.getField(controller, "phoneStateListenerMap");
        assertEquals(java.util.Set.of(13, 22), listeners.keySet());
        controller.startPhoneStateListener();
        controller.stopPhoneStateListener();
        settle();
        assertTrue(listeners.isEmpty());
    }

    @Test
    public void poweredOffSecondaryDoesNotPutBothSubscriptionsIntoAirplaneMode()
    {
        controller.startPhoneStateListener();
        settle();
        Map<Integer, PhoneStateListener> listeners = ReflectionHelpers.getField(controller, "phoneStateListenerMap");
        ServiceState off = new ServiceState();
        off.setStateOff();
        listeners.get(22).onServiceStateChanged(off);
        assertFalse(controller.isAirplaneModeActive());
        Settings.Global.putInt(RuntimeEnvironment.getApplication().getContentResolver(),
                Settings.Global.AIRPLANE_MODE_ON, 1);
        listeners.get(22).onServiceStateChanged(off);
        assertTrue(controller.isAirplaneModeActive());
    }

    @Test
    public void singleSim2ReceiptRetainsActualAndroidSubscriptionAndSlot() throws Exception
    {
        subscriptions.setActiveSubscriptionInfoList(List.of(subscription(1, 22)));
        settle();
        Map<Integer, CellInfoCallbackWrapper> callbacks = ReflectionHelpers.getField(controller, "cellInfoCallbackMap");
        callbacks.get(CellularController.DEFAULT_SUBSCRIPTION_ID).onCellInfo(Collections.emptyList());
        Map<Integer, Long> receipts = ReflectionHelpers.getField(controller, "lastAndroidReceiptLog");
        assertTrue(receipts.containsKey(CellularController.DEFAULT_SUBSCRIPTION_ID));
        Application app = RuntimeEnvironment.getApplication();
        DiagJournal.INSTANCE.flush(app);
        JSONObject receipt = null;
        for (String line : DiagJournal.INSTANCE.read(app))
        {
            JSONObject row = new JSONObject(line);
            if ("android_subscription_callback".equals(row.optString("type"))) receipt = row;
        }
        assertNotNull(receipt);
        assertEquals(22, receipt.getInt("android_subscription_id"));
        assertEquals(1, receipt.getInt("sim_slot"));
        assertEquals(0, receipt.getInt("cell_count"));
    }

    @Test
    public void topologySnapshotStaysImmutableAndSim2OnlyBindsToItsSubscription()
    {
        List<SubscriptionInfo> before = controller.getActiveSubscriptionInfoList();
        subscriptions.setActiveSubscriptionInfoList(List.of(subscription(1, 22)));
        settle();
        assertEquals(2, before.size());
        assertEquals(1, controller.getSimCount());
        assertEquals(1, controller.getActiveSubscriptionInfoList().get(0).getSimSlotIndex());
        assertNotNull(controller.getTelephonyManagerForSubscription(CellularController.DEFAULT_SUBSCRIPTION_ID));
        subscriptions.setActiveSubscriptionInfoList(Collections.emptyList());
        settle();
        assertEquals(0, controller.getSimCount());
    }

    @Test
    public void defaultDataChangeDoesNotRebuildCallbacksAndDestroyRemovesListener()
    {
        int initial = generation();
        ShadowSubscriptionManager.setDefaultDataSubscriptionId(22);
        RuntimeEnvironment.getApplication().sendBroadcast(
                new Intent("android.intent.action.ACTION_DEFAULT_DATA_SUBSCRIPTION_CHANGED"));
        settle();
        assertEquals(initial, generation());
        SubscriptionManager.OnSubscriptionsChangedListener listener =
                ReflectionHelpers.getField(controller, "subscriptionsChangedListener");
        assertTrue(subscriptions.hasOnSubscriptionsChangedListener(listener));
        controller.onDestroy();
        assertFalse(subscriptions.hasOnSubscriptionsChangedListener(listener));
        int destroyed = generation();
        subscriptions.setActiveSubscriptionInfoList(List.of(subscription(0, 99)));
        settle();
        assertEquals(destroyed, generation());
        controller = null;
    }
}
