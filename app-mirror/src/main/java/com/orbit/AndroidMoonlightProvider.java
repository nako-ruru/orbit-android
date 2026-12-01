package com.orbit;

import android.content.Intent;
import android.util.Log;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;

import aar.Aar;
import aar.ViewerProvider;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;

import com.limelight.Game;
import com.limelight.binding.PlatformBinding;
import com.limelight.computers.ComputerDatabaseManager;
import com.limelight.computers.ComputerManagerService;
import com.limelight.computers.IdentityManager;
import com.limelight.nvstream.http.*;
import com.limelight.utils.ServerHelper;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.net.SocketFactory;

public class AndroidMoonlightProvider implements ViewerProvider {

    private final MainActivity context;
    private IdentityManager managerBinder;
    ActivityResultLauncher<Intent> mStartSettingsLauncher;

    public AndroidMoonlightProvider(MainActivity context) {
        this.context = context;

        // 2. 注册回调逻辑
        mStartSettingsLauncher = context.registerForActivityResult(
                new ActivityResultContracts.StartActivityForResult(),
                result -> {
                    Aar.onConnectionTerminated(0);
                }
        );
    }

    @Override
    public void connectRemote(String sunshineAddr, String localIp) throws Exception {
        Log.i("MoonlightProvider", "connectRemote sunshineAddr=" + sunshineAddr + " localIp=" + localIp);
        ComputerDetails.AddressTuple addressTuple = createAddressTuple(sunshineAddr);
        NvHTTP httpConn = createNvHTTP(addressTuple, localIp);
        NvApp app = httpConn.getAppByName("Desktop");
        ComputerDetails computer = httpConn.getComputerDetails(true);
        ComputerDetails persistent = new ComputerDatabaseManager(context).getComputerByUUID(computer.uuid);
        computer.serverCert = persistent.serverCert;
        computer.activeAddress = addressTuple;
        doStart(app, computer, localIp);
    }

    @Override
    public long getConnectionTerminatedTime() {
        return 0;
    }

    @Override
    public long getFirstVideoPackedTime() {
        return 0;
    }

    @Override
    public long getId() {
        return 500;
    }

    @Override
    public boolean paired(String sunshineAddr, String localIp) throws Exception {
        try {
            NvHTTP httpConn = createNvHTTP(sunshineAddr, localIp);
            boolean r = paired(httpConn);
            Log.i("MoonlightProvider", "paired(" + sunshineAddr + ")=" + r);
            return r;
        } catch (Exception e) {
            Log.e("MoonlightProvider", "paired EXC addr=" + sunshineAddr, e);
            throw e;
        }
    }

    @Override
    public void pin(String sunshineAddr, String pin, String localIp) throws Exception {
        Log.i("MoonlightProvider", "pin sunshineAddr=" + sunshineAddr + " pin=" + pin);
        new Thread(() -> {
            try {
                NvHTTP httpConn = createNvHTTP(sunshineAddr, localIp);
                PairingManager pm = httpConn.getPairingManager();
                pm.pair(httpConn.getServerInfo(true), pin);
                ComputerDetails computerDetails = httpConn.getComputerDetails(true);
                computerDetails.serverCert = pm.getPairedCert();
                new ComputerDatabaseManager(this.context).updateComputer(computerDetails);
                Log.i("MoonlightProvider", "pin DONE OK addr=" + sunshineAddr);
            } catch (Exception ex) {
                Log.e("MoonlightProvider", "pin EXC addr=" + sunshineAddr, ex);
            }
        }).start();
    }

    @Override
    public void terminate() throws Exception {
    }

    @Override
    public void terminatePin() throws Exception {
    }

    private NvHTTP createNvHTTP(String sunshineAddr, String localIp) throws IOException {
        return createNvHTTP(createAddressTuple(sunshineAddr), localIp);
    }

    private NvHTTP createNvHTTP(ComputerDetails.AddressTuple addressTuple, String localIp) throws IOException {
        SocketFactory socketFactory = new BoundSocketFactory(InetAddress.getByName(localIp));
        return new NvHTTP(addressTuple, addressTuple.port - 5, "ignored", null, PlatformBinding.getCryptoProvider(context), socketFactory);
    }

    private ComputerDetails.AddressTuple createAddressTuple(String addr) {
        int port;
        String sunshineIp;
        Matcher matcher = Pattern.compile(":(\\d+)$", 0).matcher(addr);
        if(matcher.find()) {
            port = Integer.parseInt(matcher.group(1));
            sunshineIp = addr.substring(0, matcher.start());
        } else {
            port = 47989;
            sunshineIp = addr;
        }
        ComputerDetails.AddressTuple addressTuple = new ComputerDetails.AddressTuple(sunshineIp, port);
        return addressTuple;
    }

    private void doStart(NvApp app, ComputerDetails computer, String srcIP) {
        Game.listener = new NvConnectionListenerAdapter() {
            @Override
            public void connectionStarted() {
                Aar.onConnectionStarted();
            }

            @Override
            public void connectionTerminated(int errorCode) {
                // 异常断流时 Game 只弹对话框、不 finish（只有 GRACEFUL_TERMINATION 才 finish），
                // ActivityResultLauncher 回调不会触发。必须在这里通知 Go，
                // 否则 monitorSession 不结束、Game 不销毁、下次连接复用卡死。
                Aar.onConnectionTerminated(errorCode);
            }
        };
        ComputerManagerService.ComputerManagerBinder mockBinder = new ComputerManagerService().new ComputerManagerBinder() {
            public String getUniqueId() {
                if (managerBinder == null) {
                    managerBinder = new IdentityManager(context);
                }
                return managerBinder.getUniqueId();
            }
        };
        doStart(app, computer, srcIP, mockBinder);
    }

    private boolean paired(NvHTTP httpConn) throws NoSuchFieldException, IllegalAccessException, NoSuchMethodException, IOException, InvocationTargetException {
        Field httpClientShortConnectTimeout = NvHTTP.class.getDeclaredField("httpClientShortConnectTimeout");
        if(!httpClientShortConnectTimeout.isAccessible()) {
            httpClientShortConnectTimeout.setAccessible(true);
        }
        OkHttpClient client = (OkHttpClient) httpClientShortConnectTimeout.get(httpConn);
        Method openHttpConnectionToString = NvHTTP.class.getDeclaredMethod("openHttpConnectionToString", OkHttpClient.class, HttpUrl.class, String.class);
        if(!openHttpConnectionToString.isAccessible()) {
            openHttpConnectionToString.setAccessible(true);
        }
        String serverInfo = (String) openHttpConnectionToString.invoke(httpConn, client, httpConn.getHttpsUrl(true), "serverinfo");
        Matcher matcher = Pattern.compile("<PairStatus>(\\d+)</PairStatus>").matcher(serverInfo);
        if(matcher.find()) {
            String pairedState = matcher.group(1);
            return pairedState.equals("1");
        }
        return false;
    }

    private void doStart(NvApp app, ComputerDetails computer, String srcIP,
                               ComputerManagerService.ComputerManagerBinder managerBinder) {
        if (computer.state == ComputerDetails.State.OFFLINE || computer.activeAddress == null) {
            Toast.makeText(context, context.getResources().getString(com.limelight.R.string.pair_pc_offline), Toast.LENGTH_SHORT).show();
            return;
        }
        mStartSettingsLauncher.launch(ServerHelper.createStartIntent(context, app, computer, srcIP, managerBinder));
    }
}
