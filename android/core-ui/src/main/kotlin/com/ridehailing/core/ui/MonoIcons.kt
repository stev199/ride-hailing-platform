package com.ridehailing.core.ui

import androidx.compose.material.icons.materialIcon
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path

/**
 * Mono icon set (ux-overhaul): small hand-built vector glyphs for the shapes the core
 * Material icon set lacks (car silhouette, clock, chat, shield, layers, wallet, pin,
 * globe, download, send, navigation, briefcase). Everything is single-path black-fill;
 * tinting follows LocalContentColor so the glyphs stay monochrome in both themes.
 * The rest of the UI reuses androidx.material.icons.core (search, home, place, star...).
 */
object MonoIcons {

    val Car: ImageVector = materialIcon(name = "MonoCar") {
        path {
            // body: low, rounded side-view silhouette (board-05 ride cards)
            moveTo(2.5f, 14.0f)
            lineTo(5.0f, 9.2f)
            curveTo(5.4f, 8.5f, 6.1f, 8.0f, 7.0f, 8.0f)
            lineTo(12.6f, 8.0f)
            curveTo(13.5f, 8.0f, 14.3f, 8.4f, 14.8f, 9.1f)
            lineTo(17.6f, 12.4f)
            lineTo(20.2f, 13.0f)
            curveTo(21.3f, 13.3f, 22.0f, 14.2f, 22.0f, 15.3f)
            lineTo(22.0f, 16.0f)
            curveTo(22.0f, 16.8f, 21.4f, 17.4f, 20.6f, 17.4f)
            lineTo(19.6f, 17.4f)
            curveTo(19.3f, 18.9f, 18.0f, 20.0f, 16.5f, 20.0f)
            curveTo(15.0f, 20.0f, 13.7f, 18.9f, 13.4f, 17.4f)
            lineTo(10.6f, 17.4f)
            curveTo(10.3f, 18.9f, 9.0f, 20.0f, 7.5f, 20.0f)
            curveTo(6.0f, 20.0f, 4.7f, 18.9f, 4.4f, 17.4f)
            lineTo(3.6f, 17.4f)
            curveTo(2.9f, 17.4f, 2.3f, 16.9f, 2.2f, 16.2f)
            lineTo(2.0f, 15.3f)
            curveTo(1.9f, 14.8f, 2.1f, 14.3f, 2.5f, 14.0f)
            close()
        }
        path(pathFillType = PathFillType.NonZero) {
            // wheel hubs read as the board's solid black wheels at small sizes
            moveTo(7.5f, 14.6f)
            curveTo(6.6f, 14.6f, 5.9f, 15.3f, 5.9f, 16.2f)
            curveTo(5.9f, 17.1f, 6.6f, 17.8f, 7.5f, 17.8f)
            curveTo(8.4f, 17.8f, 9.1f, 17.1f, 9.1f, 16.2f)
            curveTo(9.1f, 15.3f, 8.4f, 14.6f, 7.5f, 14.6f)
            close()
            moveTo(16.5f, 14.6f)
            curveTo(15.6f, 14.6f, 14.9f, 15.3f, 14.9f, 16.2f)
            curveTo(14.9f, 17.1f, 15.6f, 17.8f, 16.5f, 17.8f)
            curveTo(17.4f, 17.8f, 18.1f, 17.1f, 18.1f, 16.2f)
            curveTo(18.1f, 15.3f, 17.4f, 14.6f, 16.5f, 14.6f)
            close()
        }
    }

    val Clock: ImageVector = materialIcon(name = "MonoClock") {
        path(pathFillType = PathFillType.EvenOdd) {
            moveTo(12.0f, 2.0f)
            curveTo(6.5f, 2.0f, 2.0f, 6.5f, 2.0f, 12.0f)
            curveTo(2.0f, 17.5f, 6.5f, 22.0f, 12.0f, 22.0f)
            curveTo(17.5f, 22.0f, 22.0f, 17.5f, 22.0f, 12.0f)
            curveTo(22.0f, 6.5f, 17.5f, 2.0f, 12.0f, 2.0f)
            close()
            moveTo(12.0f, 4.5f)
            curveTo(16.1f, 4.5f, 19.5f, 7.9f, 19.5f, 12.0f)
            curveTo(19.5f, 16.1f, 16.1f, 19.5f, 12.0f, 19.5f)
            curveTo(7.9f, 19.5f, 4.5f, 16.1f, 4.5f, 12.0f)
            curveTo(4.5f, 7.9f, 7.9f, 4.5f, 12.0f, 4.5f)
            close()
        }
        path {
            moveTo(11.0f, 6.5f)
            lineTo(13.0f, 6.5f)
            lineTo(13.0f, 12.4f)
            lineTo(16.6f, 14.5f)
            lineTo(15.6f, 16.2f)
            lineTo(11.0f, 13.6f)
            close()
        }
    }

    val Chat: ImageVector = materialIcon(name = "MonoChat") {
        path {
            moveTo(5.0f, 3.0f)
            lineTo(19.0f, 3.0f)
            curveTo(20.7f, 3.0f, 22.0f, 4.3f, 22.0f, 6.0f)
            lineTo(22.0f, 14.0f)
            curveTo(22.0f, 15.7f, 20.7f, 17.0f, 19.0f, 17.0f)
            lineTo(9.4f, 17.0f)
            lineTo(4.0f, 21.0f)
            lineTo(4.0f, 6.0f)
            curveTo(4.0f, 4.3f, 5.3f, 3.0f, 5.0f, 3.0f)
            close()
        }
    }

    val Shield: ImageVector = materialIcon(name = "MonoShield") {
        path {
            moveTo(12.0f, 1.8f)
            lineTo(20.5f, 5.0f)
            lineTo(20.5f, 11.0f)
            curveTo(20.5f, 16.4f, 17.0f, 20.9f, 12.0f, 22.5f)
            curveTo(7.0f, 20.9f, 3.5f, 16.4f, 3.5f, 11.0f)
            lineTo(3.5f, 5.0f)
            close()
        }
    }

    val Layers: ImageVector = materialIcon(name = "MonoLayers") {
        path(pathFillType = PathFillType.EvenOdd) {
            moveTo(12.0f, 2.5f)
            lineTo(21.8f, 7.7f)
            lineTo(12.0f, 12.9f)
            lineTo(2.2f, 7.7f)
            close()
        }
        path {
            moveTo(4.6f, 10.7f)
            lineTo(12.0f, 14.7f)
            lineTo(19.4f, 10.7f)
            lineTo(21.8f, 12.0f)
            lineTo(12.0f, 17.2f)
            lineTo(2.2f, 12.0f)
            close()
        }
        path {
            moveTo(4.6f, 15.1f)
            lineTo(12.0f, 19.1f)
            lineTo(19.4f, 15.1f)
            lineTo(21.8f, 16.4f)
            lineTo(12.0f, 21.6f)
            lineTo(2.2f, 16.4f)
            close()
        }
    }

    val Wallet: ImageVector = materialIcon(name = "MonoWallet") {
        path {
            moveTo(4.0f, 4.5f)
            lineTo(18.0f, 4.5f)
            curveTo(19.9f, 4.5f, 21.5f, 6.1f, 21.5f, 8.0f)
            lineTo(21.5f, 16.5f)
            curveTo(21.5f, 18.4f, 19.9f, 20.0f, 18.0f, 20.0f)
            lineTo(4.0f, 20.0f)
            curveTo(2.6f, 20.0f, 1.5f, 18.9f, 1.5f, 17.5f)
            lineTo(1.5f, 7.0f)
            curveTo(1.5f, 5.6f, 2.6f, 4.5f, 4.0f, 4.5f)
            close()
        }
        path {
            moveTo(14.2f, 10.2f)
            curveTo(13.1f, 10.2f, 12.2f, 11.1f, 12.2f, 12.2f)
            curveTo(12.2f, 13.3f, 13.1f, 14.2f, 14.2f, 14.2f)
            lineTo(21.5f, 14.2f)
            lineTo(21.5f, 10.2f)
            close()
        }
    }

    val Pin: ImageVector = materialIcon(name = "MonoPin") {
        path(pathFillType = PathFillType.EvenOdd) {
            moveTo(12.0f, 1.8f)
            curveTo(7.5f, 1.8f, 3.9f, 5.4f, 3.9f, 9.9f)
            curveTo(3.9f, 15.6f, 12.0f, 22.4f, 12.0f, 22.4f)
            curveTo(12.0f, 22.4f, 20.1f, 15.6f, 20.1f, 9.9f)
            curveTo(20.1f, 5.4f, 16.5f, 1.8f, 12.0f, 1.8f)
            close()
            moveTo(12.0f, 12.7f)
            curveTo(10.2f, 12.7f, 8.8f, 11.3f, 8.8f, 9.5f)
            curveTo(8.8f, 7.7f, 10.2f, 6.3f, 12.0f, 6.3f)
            curveTo(13.8f, 6.3f, 15.2f, 7.7f, 15.2f, 9.5f)
            curveTo(15.2f, 11.3f, 13.8f, 12.7f, 12.0f, 12.7f)
            close()
        }
    }

    val Globe: ImageVector = materialIcon(name = "MonoGlobe") {
        path(pathFillType = PathFillType.EvenOdd) {
            moveTo(12.0f, 2.0f)
            curveTo(6.5f, 2.0f, 2.0f, 6.5f, 2.0f, 12.0f)
            curveTo(2.0f, 17.5f, 6.5f, 22.0f, 12.0f, 22.0f)
            curveTo(17.5f, 22.0f, 22.0f, 17.5f, 22.0f, 12.0f)
            curveTo(22.0f, 6.5f, 17.5f, 2.0f, 12.0f, 2.0f)
            close()
            moveTo(12.0f, 4.5f)
            curveTo(16.1f, 4.5f, 19.5f, 7.9f, 19.5f, 12.0f)
            curveTo(19.5f, 16.1f, 16.1f, 19.5f, 12.0f, 19.5f)
            curveTo(7.9f, 19.5f, 4.5f, 16.1f, 4.5f, 12.0f)
            curveTo(4.5f, 7.9f, 7.9f, 4.5f, 12.0f, 4.5f)
            close()
        }
        path {
            moveTo(2.5f, 11.0f)
            lineTo(21.5f, 11.0f)
            lineTo(21.5f, 13.0f)
            lineTo(2.5f, 13.0f)
            close()
        }
        path {
            // meridian ellipse ring
            moveTo(12.0f, 2.0f)
            curveTo(9.9f, 2.0f, 8.2f, 6.4f, 8.2f, 12.0f)
            curveTo(8.2f, 17.6f, 9.9f, 22.0f, 12.0f, 22.0f)
            curveTo(14.1f, 22.0f, 15.8f, 17.6f, 15.8f, 12.0f)
            curveTo(15.8f, 6.4f, 14.1f, 2.0f, 12.0f, 2.0f)
            close()
            moveTo(12.0f, 4.5f)
            curveTo(12.9f, 4.5f, 13.7f, 7.7f, 13.7f, 12.0f)
            curveTo(13.7f, 16.3f, 12.9f, 19.5f, 12.0f, 19.5f)
            curveTo(11.1f, 19.5f, 10.3f, 16.3f, 10.3f, 12.0f)
            curveTo(10.3f, 7.7f, 11.1f, 4.5f, 12.0f, 4.5f)
            close()
        }
    }

    val Download: ImageVector = materialIcon(name = "MonoDownload") {
        path {
            moveTo(11.0f, 3.0f)
            lineTo(13.0f, 3.0f)
            lineTo(13.0f, 10.2f)
            lineTo(16.0f, 7.2f)
            lineTo(17.6f, 8.8f)
            lineTo(12.0f, 14.4f)
            lineTo(6.4f, 8.8f)
            lineTo(8.0f, 7.2f)
            lineTo(11.0f, 10.2f)
            close()
            moveTo(3.5f, 16.5f)
            lineTo(20.5f, 16.5f)
            lineTo(20.5f, 19.0f)
            lineTo(3.5f, 19.0f)
            close()
        }
    }

    val Send: ImageVector = materialIcon(name = "MonoSend") {
        path {
            moveTo(2.2f, 21.2f)
            lineTo(22.5f, 12.0f)
            lineTo(2.2f, 2.8f)
            lineTo(2.2f, 9.8f)
            lineTo(16.8f, 12.0f)
            lineTo(2.2f, 14.2f)
            close()
        }
    }

    val Navigate: ImageVector = materialIcon(name = "MonoNavigate") {
        path {
            moveTo(21.5f, 2.5f)
            lineTo(2.8f, 10.3f)
            lineTo(10.4f, 13.4f)
            lineTo(13.5f, 21.2f)
            close()
        }
    }

    val Briefcase: ImageVector = materialIcon(name = "MonoBriefcase") {
        path {
            moveTo(9.0f, 3.5f)
            lineTo(15.0f, 3.5f)
            curveTo(15.8f, 3.5f, 16.5f, 4.2f, 16.5f, 5.0f)
            lineTo(16.5f, 7.0f)
            lineTo(20.0f, 7.0f)
            curveTo(21.1f, 7.0f, 22.0f, 7.9f, 22.0f, 9.0f)
            lineTo(22.0f, 18.5f)
            curveTo(22.0f, 19.6f, 21.1f, 20.5f, 20.0f, 20.5f)
            lineTo(4.0f, 20.5f)
            curveTo(2.9f, 20.5f, 2.0f, 19.6f, 2.0f, 18.5f)
            lineTo(2.0f, 9.0f)
            curveTo(2.0f, 7.9f, 2.9f, 7.0f, 4.0f, 7.0f)
            lineTo(7.5f, 7.0f)
            lineTo(7.5f, 5.0f)
            curveTo(7.5f, 4.2f, 8.2f, 3.5f, 9.0f, 3.5f)
            close()
            moveTo(9.5f, 5.5f)
            lineTo(9.5f, 7.0f)
            lineTo(14.5f, 7.0f)
            lineTo(14.5f, 5.5f)
            close()
        }
    }

    /** Right-pointing disclosure used by settings rows (thin, board-08). */
    val ChevronRight: ImageVector = materialIcon(name = "MonoChevronRight") {
        path {
            moveTo(9.0f, 4.8f)
            lineTo(16.2f, 12.0f)
            lineTo(9.0f, 19.2f)
            lineTo(7.2f, 17.4f)
            lineTo(12.6f, 12.0f)
            lineTo(7.2f, 6.6f)
            close()
        }
    }

    /** Down-pointing disclosure (board-08 expandable account rows). */
    val ChevronDown: ImageVector = materialIcon(name = "MonoChevronDown") {
        path {
            moveTo(4.8f, 9.0f)
            lineTo(12.0f, 16.2f)
            lineTo(19.2f, 9.0f)
            lineTo(17.4f, 7.2f)
            lineTo(12.0f, 12.6f)
            lineTo(6.6f, 7.2f)
            close()
        }
    }

    /** Back arrow (board-03/05/11 circle button). */
    val Back: ImageVector = materialIcon(name = "MonoBack") {
        path {
            moveTo(19.2f, 11.0f)
            lineTo(11.3f, 3.1f)
            lineTo(13.0f, 1.4f)
            lineTo(22.6f, 11.0f)
            lineTo(13.0f, 20.6f)
            lineTo(11.3f, 18.9f)
            lineTo(19.2f, 11.0f)
            close()
        }
    }
}
