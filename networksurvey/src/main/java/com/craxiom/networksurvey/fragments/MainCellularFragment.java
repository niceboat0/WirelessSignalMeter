package com.craxiom.networksurvey.fragments;

import android.Manifest;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.telephony.SubscriptionInfo;
import android.telephony.SubscriptionManager;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;
import androidx.fragment.app.Fragment;
import androidx.lifecycle.LiveData;
import androidx.lifecycle.MutableLiveData;
import androidx.localbroadcastmanager.content.LocalBroadcastManager;

import com.craxiom.networksurvey.R;
import com.craxiom.networksurvey.databinding.FragmentCellularSimpleBinding;
import com.craxiom.networksurvey.fragments.model.CellularViewModel;
import com.craxiom.networksurvey.services.NetworkSurveyService;
import com.craxiom.networksurvey.services.controller.CellularController;
import com.craxiom.networksurvey.ui.main.appbar.FragmentTopBarScroll;
import com.craxiom.networksurvey.ui.rootdiag.SimSelection;

import java.util.List;
import java.util.ArrayList;
import java.util.Comparator;


/**
 * 蜂窝页面容器 Fragment。
 *
 * 不再使用 TabLayout + ViewPager2 切换 SIM 卡，改为只持有一个 {@link NetworkDetailsFragment}，
 * SIM 切换通过信号页顶栏的 SIM 按钮完成（{@link #switchToNextSim()}），
 * 由 Compose 层调用。
 */
public class MainCellularFragment extends AServiceDataFragment
{
    private List<SubscriptionInfo> activeSubscriptionInfoList;
    private BroadcastReceiver simBroadcastReceiver;
    private FragmentCellularSimpleBinding binding;
    private final FragmentTopBarScroll topBarScroll = new FragmentTopBarScroll();

    private final MutableLiveData<CellularViewModel> cellularModel = new MutableLiveData<>();
    private final MutableLiveData<Boolean> detailsVisible = new MutableLiveData<>(false);

    public LiveData<Boolean> getDetailsVisible()
    {
        return detailsVisible;
    }

    public void setDetailsVisible(boolean visible)
    {
        if (!Boolean.valueOf(visible).equals(detailsVisible.getValue())) detailsVisible.setValue(visible);
    }

    public LiveData<CellularViewModel> getCellularModel()
    {
        return cellularModel;
    }

    void setCellularModel(CellularViewModel model)
    {
        cellularModel.setValue(model);
    }

    // 当前选中的 SIM 索引（静态，跨 Fragment 重建保持）
    private static int currentSimIndex = 0;

    /** SIM 切换回调，由 Compose 层注册 */
    public interface OnSimSwitchCallback {
        void onSimSwitched(int simIndex, int simCount, String label);
    }

    private OnSimSwitchCallback simSwitchCallback;

    /** 暴露已绑定的 Service 引用，供子 Fragment 直接复用（跳过重复 bindService） */
    public NetworkSurveyService getService() {
        return service;
    }

    public void setSimSwitchCallback(OnSimSwitchCallback callback) {
        this.simSwitchCallback = callback;
        if (callback != null) {
            callback.onSimSwitched(currentSimIndex, getSimCount(), getCurrentSimLabel());
        }
    }

    public FragmentTopBarScroll getTopBarScroll() {
        return topBarScroll;
    }

    /** 获取当前 SIM 数量 */
    public int getSimCount() {
        return activeSubscriptionInfoList == null ? 0 : activeSubscriptionInfoList.size();
    }

    /** 获取当前 SIM 索引 */
    public int getCurrentSimIndex() {
        return currentSimIndex;
    }

    /** Active Android subscription id for the selected SIM, or INVALID if unknown. */
    public int getCurrentSubscriptionId() {
        if (activeSubscriptionInfoList == null || activeSubscriptionInfoList.isEmpty()) {
            return SubscriptionManager.INVALID_SUBSCRIPTION_ID;
        }
        int index = currentSimIndex;
        if (index < 0 || index >= activeSubscriptionInfoList.size()) index = 0;
        return activeSubscriptionInfoList.get(index).getSubscriptionId();
    }

    /** Physical slot (0-based) of the selected SIM, or -1 if unknown. */
    public int getCurrentSimSlotIndex() {
        if (activeSubscriptionInfoList == null || activeSubscriptionInfoList.isEmpty()) return -1;
        int index = currentSimIndex;
        if (index < 0 || index >= activeSubscriptionInfoList.size()) index = 0;
        return activeSubscriptionInfoList.get(index).getSimSlotIndex();
    }

    public String getSimTopology() {
        if (activeSubscriptionInfoList == null) return "";
        return activeSubscriptionInfoList.stream()
                .map(info -> info.getSimSlotIndex() + ":" + info.getSubscriptionId())
                .sorted().collect(java.util.stream.Collectors.joining(","));
    }

    /** 获取当前 SIM 标签 */
    public String getCurrentSimLabel() {
        if (activeSubscriptionInfoList == null || activeSubscriptionInfoList.isEmpty()) return "No SIM";
        int index = currentSimIndex;
        if (index < 0 || index >= activeSubscriptionInfoList.size()) index = 0;
        SubscriptionInfo subscription = activeSubscriptionInfoList.get(index);
        CharSequence carrier = subscription.getCarrierName();
        String slotLabel = "SIM " + (subscription.getSimSlotIndex() + 1);
        if (carrier == null || carrier.length() == 0) return slotLabel;
        return activeSubscriptionInfoList.size() > 1 ? carrier + " · " + slotLabel : carrier.toString();
    }

    /** 切换到下一个 SIM（在 SIM1 / SIM2 之间循环切换） */
    public void switchToNextSim() {
        if (activeSubscriptionInfoList == null || activeSubscriptionInfoList.size() <= 1) return;
        currentSimIndex = (currentSimIndex + 1) % activeSubscriptionInfoList.size();
        showNetworkDetailsFragment();
        if (simSwitchCallback != null) {
            simSwitchCallback.onSimSwitched(currentSimIndex, activeSubscriptionInfoList.size(), getCurrentSimLabel());
        }
    }

    @Override
    public void onCreate(@Nullable Bundle savedInstanceState)
    {
        super.onCreate(savedInstanceState);

        simBroadcastReceiver = new BroadcastReceiver()
        {
            @Override
            public void onReceive(Context context, Intent intent)
            {
                if (intent == null) return;

                if (service != null && isAdded()) updateSubscriptions(service);
            }
        };

        Context context = getContext();
        if (context != null)
        {
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_PHONE_STATE)
                    == PackageManager.PERMISSION_GRANTED)
            {
                final SubscriptionManager subscriptions = context.getSystemService(SubscriptionManager.class);
                if (subscriptions != null)
                {
                    try
                    {
                        setActiveSubscriptions(subscriptions.getActiveSubscriptionInfoList());
                    } catch (SecurityException ignored)
                    {
                        // The service refreshes the list after binding.
                    }
                }
            }
            LocalBroadcastManager.getInstance(context).registerReceiver(simBroadcastReceiver,
                    new IntentFilter(CellularController.SUBSCRIPTIONS_UPDATED));
        }
    }

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
                             @Nullable Bundle savedInstanceState)
    {
        binding = FragmentCellularSimpleBinding.inflate(inflater, container, false);
        return binding.getRoot();
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState)
    {
        super.onViewCreated(view, savedInstanceState);
        showNetworkDetailsFragment();
    }

    @Override
    public void onResume()
    {
        super.onResume();

        View view = getView();
        if (view != null)
        {
            view.setKeepScreenOn(false);
        }

        startAndBindToService();
    }

    @Override
    public void onDestroy()
    {
        Context context = getContext();
        if (context != null)
        {
            LocalBroadcastManager.getInstance(context).unregisterReceiver(simBroadcastReceiver);
        }

        super.onDestroy();
    }

    @Override
    protected void onSurveyServiceConnected(NetworkSurveyService service)
    {
        updateSubscriptions(service);
    }

    private void updateSubscriptions(NetworkSurveyService service)
    {
        setActiveSubscriptions(service.getActiveSubscriptionInfoList());
        showNetworkDetailsFragment();

        // 通知 Compose 层当前 SIM 状态
        if (simSwitchCallback != null) {
            simSwitchCallback.onSimSwitched(currentSimIndex, activeSubscriptionInfoList.size(), getCurrentSimLabel());
        }
    }

    private void setActiveSubscriptions(List<SubscriptionInfo> subscriptions)
    {
        final int previousSubscriptionId = getCurrentSubscriptionId();
        List<SubscriptionInfo> normalized = subscriptions == null
                ? new ArrayList<>()
                : new ArrayList<>(subscriptions);
        normalized.removeIf(info -> info == null);
        normalized.sort(Comparator
                .comparingInt(SubscriptionInfo::getSimSlotIndex)
                .thenComparingInt(SubscriptionInfo::getSubscriptionId));
        activeSubscriptionInfoList = normalized;
        if (currentSimIndex >= activeSubscriptionInfoList.size()) currentSimIndex = 0;
        for (int i = 0; i < activeSubscriptionInfoList.size(); i++) {
            if (activeSubscriptionInfoList.get(i).getSubscriptionId() == previousSubscriptionId) {
                currentSimIndex = i;
                break;
            }
        }
        Context context = getContext();
        int selectedSlot = context == null ? 0 : SimSelection.savedSlot(context);
        for (int i = 0; i < activeSubscriptionInfoList.size(); i++) {
            if (activeSubscriptionInfoList.get(i).getSimSlotIndex() + 1 == selectedSlot) {
                currentSimIndex = i;
                break;
            }
        }
    }

    /** 根据当前 SIM 索引创建/替换 NetworkDetailsFragment */
    private void showNetworkDetailsFragment()
    {
        if (getView() == null) return;

        final int uiSubscriptionId = getCurrentSubscriptionId();
        final int subscriptionId = getSimCount() > 1
                ? uiSubscriptionId : CellularController.DEFAULT_SUBSCRIPTION_ID;

        Fragment current = getChildFragmentManager().findFragmentById(R.id.cellular_detail_container);
        if (current instanceof NetworkDetailsFragment && current.getArguments() != null &&
                current.getArguments().getInt(NetworkDetailsFragment.SUBSCRIPTION_ID_KEY) == subscriptionId &&
                current.getArguments().getInt(NetworkDetailsFragment.UI_SUBSCRIPTION_ID_KEY,
                        SubscriptionManager.INVALID_SUBSCRIPTION_ID) == uiSubscriptionId) return;

        NetworkDetailsFragment fragment = new NetworkDetailsFragment();
        Bundle args = new Bundle();
        args.putInt(NetworkDetailsFragment.SUBSCRIPTION_ID_KEY, subscriptionId);
        args.putInt(NetworkDetailsFragment.UI_SUBSCRIPTION_ID_KEY, uiSubscriptionId);
        fragment.setArguments(args);

        cellularModel.setValue(null);
        getChildFragmentManager().beginTransaction()
                .replace(R.id.cellular_detail_container, fragment)
                .commitAllowingStateLoss();
    }

    @Override
    protected void onSurveyServiceDisconnecting(NetworkSurveyService service)
    {
        super.onSurveyServiceDisconnecting(service);
    }
}
