package com.github.tvbox.osc.util;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.Collections;
import java.util.List;

import timber.log.Timber;

/**
 * 网络工具：获取设备局域网 IPv4 地址
 * 同时兼容 WiFi 与有线网络（很多电视盒子使用以太网）
 */
public class NetworkUtil {

    private NetworkUtil() {}

    /**
     * 获取本机局域网 IPv4 地址（站点内网地址优先）
     *
     * @return 形如 192.168.x.x 的地址；获取不到返回 null
     */
    public static String getLocalIpAddress() {
        try {
            List<NetworkInterface> interfaces = Collections.list(NetworkInterface.getNetworkInterfaces());
            String fallback = null;
            for (NetworkInterface ni : interfaces) {
                if (!ni.isUp() || ni.isLoopback() || ni.isVirtual()) continue;
                for (InetAddress addr : Collections.list(ni.getInetAddresses())) {
                    if (addr.isLoopbackAddress() || !(addr instanceof Inet4Address)) continue;
                    String ip = addr.getHostAddress();
                    if (ip == null) continue;
                    // 优先返回站点内网地址
                    if (addr.isSiteLocalAddress()) {
                        return ip;
                    }
                    if (fallback == null) fallback = ip;
                }
            }
            return fallback;
        } catch (Exception e) {
            Timber.e(e, "获取本机 IP 失败");
            return null;
        }
    }
}
