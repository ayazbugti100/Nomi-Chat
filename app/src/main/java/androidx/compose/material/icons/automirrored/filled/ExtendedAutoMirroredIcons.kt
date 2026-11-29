package androidx.compose.material.icons.automirrored.filled

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.materialIcon
import androidx.compose.material.icons.materialPath
import androidx.compose.ui.graphics.vector.ImageVector

private var _automirrored_filled_callMade: ImageVector? = null
val Icons.AutoMirrored.Filled.CallMade: ImageVector
    get() {
        _automirrored_filled_callMade?.let { return it }
        return materialIcon(name = "automirrored.filled.CallMade", autoMirror = true) {
            materialPath {
                moveTo(9.0f, 5.0f)
                verticalLineToRelative(2f)
                horizontalLineToRelative(6.59f)
                lineTo(4.0f, 18.59f)
                lineTo(5.41f, 20.0f)
                lineTo(17.0f, 8.41f)
                verticalLineTo(15.0f)
                horizontalLineToRelative(2f)
                verticalLineTo(5.0f)
                close()
            }
        }.also { _automirrored_filled_callMade = it }
    }

private var _automirrored_filled_callReceived: ImageVector? = null
val Icons.AutoMirrored.Filled.CallReceived: ImageVector
    get() {
        _automirrored_filled_callReceived?.let { return it }
        return materialIcon(name = "automirrored.filled.CallReceived", autoMirror = true) {
            materialPath {
                moveTo(20.0f, 5.41f)
                lineTo(18.59f, 4.0f)
                lineTo(7.0f, 15.59f)
                verticalLineTo(9.0f)
                horizontalLineTo(5.0f)
                verticalLineToRelative(10.0f)
                horizontalLineToRelative(10.0f)
                verticalLineToRelative(-2.0f)
                horizontalLineTo(8.41f)
                close()
            }
        }.also { _automirrored_filled_callReceived = it }
    }

private var _automirrored_filled_chat: ImageVector? = null
val Icons.AutoMirrored.Filled.Chat: ImageVector
    get() {
        _automirrored_filled_chat?.let { return it }
        return materialIcon(name = "automirrored.filled.Chat", autoMirror = true) {
            materialPath {
                moveTo(20.0f, 2f)
                lineTo(4.0f, 2f)
                curveToRelative(-1.1f, 0f, -1.99f, 0.9f, -1.99f, 2f)
                lineTo(2f, 22.0f)
                lineToRelative(4.0f, -4.0f)
                horizontalLineToRelative(14.0f)
                curveToRelative(1.1f, 0f, 2f, -0.9f, 2f, -2.0f)
                lineTo(22.0f, 4.0f)
                curveToRelative(0f, -1.1f, -0.9f, -2.0f, -2.0f, -2.0f)
                close()
                moveTo(6.0f, 9.0f)
                horizontalLineToRelative(12.0f)
                verticalLineToRelative(2f)
                lineTo(6.0f, 11.0f)
                lineTo(6.0f, 9.0f)
                close()
                moveTo(14.0f, 14.0f)
                lineTo(6.0f, 14.0f)
                verticalLineToRelative(-2.0f)
                horizontalLineToRelative(8.0f)
                verticalLineToRelative(2f)
                close()
                moveTo(18.0f, 8.0f)
                lineTo(6.0f, 8.0f)
                lineTo(6.0f, 6.0f)
                horizontalLineToRelative(12.0f)
                verticalLineToRelative(2f)
                close()
            }
        }.also { _automirrored_filled_chat = it }
    }

private var _automirrored_filled_logout: ImageVector? = null
val Icons.AutoMirrored.Filled.Logout: ImageVector
    get() {
        _automirrored_filled_logout?.let { return it }
        return materialIcon(name = "automirrored.filled.Logout", autoMirror = true) {
            materialPath {
                moveTo(17.0f, 7.0f)
                lineToRelative(-1.41f, 1.41f)
                lineTo(18.17f, 11.0f)
                horizontalLineTo(8.0f)
                verticalLineToRelative(2f)
                horizontalLineToRelative(10.17f)
                lineToRelative(-2.58f, 2.58f)
                lineTo(17.0f, 17.0f)
                lineToRelative(5.0f, -5.0f)
                close()
                moveTo(4.0f, 5.0f)
                horizontalLineToRelative(8.0f)
                verticalLineTo(3.0f)
                horizontalLineTo(4.0f)
                curveToRelative(-1.1f, 0f, -2.0f, 0.9f, -2.0f, 2f)
                verticalLineToRelative(14.0f)
                curveToRelative(0f, 1.1f, 0.9f, 2f, 2f, 2f)
                horizontalLineToRelative(8.0f)
                verticalLineToRelative(-2.0f)
                horizontalLineTo(4.0f)
                verticalLineTo(5.0f)
                close()
            }
        }.also { _automirrored_filled_logout = it }
    }
