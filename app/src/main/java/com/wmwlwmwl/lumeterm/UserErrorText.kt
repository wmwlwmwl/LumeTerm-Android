package com.wmwlwmwl.lumeterm

import android.content.Context

/** 编辑器预期文件错误的本地化映射，避免英文界面显示中文原因 */
fun Context.editorErrorText(error: Throwable?): String {
    if (error == null) return getString(R.string.error_unknown)
    val message = error.message.orEmpty()
    return when {
        error is FileTooLargeException -> getString(R.string.editor_error_too_large)
        error is UnsupportedTextFileException -> getString(R.string.editor_error_unsupported)
        message == "文件不存在" || message == "目标文件不存在，已取消保存" -> getString(R.string.editor_error_not_found)
        message == "文件在读取过程中被修改，请重试" -> getString(R.string.editor_error_changed)
        message == "无法解析符号链接目标，已保留原文件" -> getString(R.string.editor_error_symlink)
        message == "无法替换文件，已保留原文件" -> getString(R.string.editor_error_replace_failed)
        message == "无法写入该目录" -> getString(R.string.editor_error_write_dir)
        message == "文件超过 2 MB，无法保存" -> getString(R.string.editor_too_large_to_save)
        message == "目标已变为符号链接或文件夹，已取消保存" -> getString(R.string.editor_error_target_changed)
        message == "目标在保存期间发生变化，已取消保存，请重试" -> getString(R.string.editor_error_target_changed_retry)
        message == "无法保留原文件所有者或权限，已取消保存" -> getString(R.string.editor_error_owner_perms)
        message == "无法记录待确认提交，已取消操作" -> getString(R.string.editor_error_pending_commit)
        message.startsWith("当前编码 ") -> getString(R.string.editor_error_unencodable)
        else -> userErrorText(error)
    }
}

fun Context.userErrorText(error: Throwable?): String {
    if (error == null) return getString(R.string.error_unknown)
    val message = error.message.orEmpty()
    val suffix = message.substringAfter(':', "").trim().takeIf { it.isNotBlank() }?.let { ": $it" }.orEmpty()
    return when {
        error is SyncInProgressException -> getString(R.string.sync_in_progress)
        error is RecoveryPasswordException -> getString(R.string.error_recovery_password)
        error is NoBackupException -> getString(R.string.error_no_cloud_backup)
        error is SnapshotFormatException || message.contains("备份") || message.contains("LUMIN2") || message == "加密数据格式无效" -> getString(R.string.error_invalid_backup)
        message.startsWith("WebDAV ") -> getString(R.string.error_webdav_request, suffix)
        message.startsWith("R2 ") -> getString(R.string.error_r2_request, suffix)
        message.startsWith("SFTP 主机密钥未接受") -> getString(R.string.error_sftp_host_key_rejected, suffix)
        message.startsWith("FTPS 证书未接受") -> getString(R.string.error_ftps_certificate_rejected, suffix)
        message.startsWith("FTP ") || message.startsWith("FTPS ") -> getString(R.string.error_ftp_request, suffix)
        message == "本地数据保存失败" || message == "本地同步快照保存失败" -> getString(R.string.error_local_save)
        message == "未配置同步后端" -> getString(R.string.error_sync_backend_missing)
        message.isNotBlank() -> message
        else -> error.javaClass.simpleName.ifBlank { getString(R.string.error_unknown) }
    }
}
