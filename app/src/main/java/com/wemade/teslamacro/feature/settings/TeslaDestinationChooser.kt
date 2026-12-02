package com.wemade.teslamacro.feature.settings

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import com.wemade.teslamacro.data.nav.TeslaDestinationSelection
import com.wemade.teslamacro.data.nav.TeslaNavigationShare
import com.wemade.teslamacro.ui.theme.*
import kotlinx.coroutines.launch

/** 테스트 모드는 선택 대신 테슬라로 보냈을 주소와 실제 전달값(좌표)만 내비 위에 보여준다. */
@Composable
internal fun TeslaDestinationChooser(request: TeslaDestinationSelection, sharing: TeslaNavigationShare, maxHeight: Dp) {
    val scope = rememberCoroutineScope()
    val preview = request.preview
    Surface(shape = RoundedCornerShape(Radius.card), color = T.Carbon,
        border = BorderStroke(Stroke.thin, T.Hairline)) {
        Column(Modifier.heightIn(max = maxHeight).verticalScroll(rememberScrollState()).padding(Space.md)) {
            Text("테스트 · 테슬라로 보낼 목적지", style = MaterialTheme.typography.titleLarge, color = T.Ink)
            Spacer(Modifier.height(Space.sm))
            Text(preview.address, style = MaterialTheme.typography.bodyLarge, color = T.Ink)
            if (preview.shareText != preview.address) {
                Text(preview.shareText, style = MaterialTheme.typography.bodySmall, color = T.InkMuted)
            }
            TextButton(onClick = { scope.launch { sharing.dismiss(request.id) } },
                modifier = Modifier.heightIn(min = Space.xxl)) { Text("닫기") }
        }
    }
}
