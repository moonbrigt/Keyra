package cn.keyra.community;

import android.content.Context;
import cn.keyra.community.usb.UsbParking;

/** Both access modes use the same local, ordinary ADB service. */
final class UsbPower {
    static String run(Context context,String action){
        if(!action.matches("STATUS|APPLY|REVERT|RELEASE"))return "ERROR";
        return UsbParking.run(context,action);
    }
    static String describe(String result){
        switch(result){
            case "ON":return "ADB 保电设置已读回开启。退出应用仍有效，开机后会尝试补设。供电效果还需用 C3 验证。";
            case "OFF":return "ADB 保电已关闭。";
            case "OFF_MODULE":return "ADB 开关已关闭。检测到 ROOT 模块，请核对原模块状态。";
            case "MODULE_UNKNOWN":return "ADB 无法确认 ROOT 模块是否暂停，未开启第二套保电。请核对原模块。";
            case "EXTERNAL":return "系统开关已开启，无法核实旧版安装状态。未改动，请重新读取。";
            case "LEGACY_INSTALLED":return "系统开关已开启，旧版 USB 驻车保电仍在。请先核对旧版或其他保电设置。";
            case "UNMANAGED":return "未检测到旧版，系统开关仍开启。来源无法确定，确认没有其他功能使用后可单独关闭。";
            case "RELEASED":return "原有 ADB 开关已关闭并回读，ROOT 保电设置未改动。";
            case "CHANGED":return "开关状态或管理方式已变化，请重新读取。";
            case "UNCONFIRMED":return "无法确认开关已关闭，未安排重试。请重新读取供电状态。";
            case "NEED_AUTH":return "尚未确认本机 ADB 授权，请点「授权并检查 ADB 权限」。";
            case "OFFLINE":return "本机 ADB 未连接，请开启车机调试服务并重新检查。";
            case "MISMATCH":return "未确认系统支持 USB 保活。请核对普通 ADB 权限和原厂 USB 供电配置。";
            case "PENDING_ON":return "自动补设已保存，尚未确认开关开启。";
            case "PENDING_OFF":return "自动开启已取消，等待 ADB 恢复后完成回退。";
            case "CONFLICT":return "检测到旧 ROOT 模块正在保电，未开启 ADB。请先停用原模块。";
            default:return "本次操作未确认，请检查权限并重新读取状态。";
        }
    }
}
