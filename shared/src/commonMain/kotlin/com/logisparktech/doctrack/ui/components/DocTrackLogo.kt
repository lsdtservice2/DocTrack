package com.logisparktech.doctrack.ui.components

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.graphics.vector.group
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * The DocTrack app icon (document + reminder clock on the indigo gradient), drawn as a vector.
 * Same artwork as branding/doctrack-icon.svg and the launcher icons, cropped to the visible 72-unit area.
 */
val DocTrackLogo: ImageVector by lazy {
    ImageVector.Builder(
        name = "DocTrackLogo",
        defaultWidth = 72.dp,
        defaultHeight = 72.dp,
        viewportWidth = 72f,
        viewportHeight = 72f,
    ).apply {
        group(translationX = -18f, translationY = -18f) {
            addPath(
                pathData = addPathNodes("M0,0h108v108h-108z"),
                fill = Brush.linearGradient(
                    colors = listOf(Color(0xFF6366F1), Color(0xFF4338CA)),
                    start = Offset(18f, 18f),
                    end = Offset(90f, 90f),
                ),
            )
            addPath(
                addPathNodes("M37,27H57L67,37V49.13A16,16 0,0 0,54.42 77H37A4,4 0,0 1,33 73V31A4,4 0,0 1,37 27Z"),
                fill = SolidColor(Color.White),
            )
            addPath(addPathNodes("M57,27V34A3,3 0,0 0,60 37H67Z"), fill = SolidColor(Color(0xFFC7D2FE)))
            addPath(
                addPathNodes(
                    "M40.7,42H59.3A1.7,1.7 0,0 1,59.3 45.4H40.7A1.7,1.7 0,0 1,40.7 42Z " +
                        "M40.7,49.5H50.3A1.7,1.7 0,0 1,50.3 52.9H40.7A1.7,1.7 0,0 1,40.7 49.5Z " +
                        "M40.7,57H45.3A1.7,1.7 0,0 1,45.3 60.4H40.7A1.7,1.7 0,0 1,40.7 57Z",
                ),
                fill = SolidColor(Color(0xFFC7D2FE)),
            )
            addPath(addPathNodes("M52,65A13,13 0,1 0,78 65A13,13 0,1 0,52 65Z"), fill = SolidColor(Color(0xFFFBBF24)))
            addPath(
                addPathNodes("M63.7,58A1.3,1.3 0,0 1,66.3 58V63.7H70A1.3,1.3 0,0 1,70 66.3H65A1.3,1.3 0,0 1,63.7 65Z"),
                fill = SolidColor(Color(0xFF1E1B4B)),
            )
        }
    }.build()
}

/** The app logo as a rounded-square tile, like the launcher icon. */
@Composable
fun DocTrackLogoMark(size: Dp, modifier: Modifier = Modifier, contentDescription: String? = null) {
    Image(
        imageVector = DocTrackLogo,
        contentDescription = contentDescription,
        modifier = modifier
            .size(size)
            .clip(RoundedCornerShape(size * 0.24f)),
    )
}
