package dev.filmroom.ui

import android.content.Context
import dev.filmroom.i18n.L10n
import java.util.Locale

/** Four-language UI copy for Filmroom Export History & Finished-Photo Preview A+B V3. */
internal enum class ExportV3Text(val zh: String, val en: String, val ja: String, val ko: String) {
    PREVIEW("预览", "Preview", "プレビュー", "미리보기"),
    EXPAND("展开", "Expand", "展開", "펼치기"),
    COLLAPSE("收起", "Collapse", "閉じる", "접기"),
    LIVE("Live", "Live", "Live", "Live"),
    STILL("静态", "Still", "静止画", "정지"),
    LIGHT_TABLE("观片台", "Light table", "ライトテーブル", "라이트 테이블"),
    VIEWFINDER("取景器", "Viewfinder", "ファインダー", "뷰파인더"),
    REPLAY("重播", "Replay", "再生", "다시 재생"),
    EXPORT_VIDEO("导出视频", "Export video", "動画を書き出す", "동영상 내보내기"),
    EXPORT_LIVE_PHOTO("导出 Live Photo", "Export Live Photo", "Live Photoを書き出す", "Live Photo 내보내기"),
    SYSTEM_GALLERY("系统相册", "System gallery", "システム写真", "시스템 갤러리"),
    SYSTEM_PLAYER("系统播放器", "System player", "システムプレーヤー", "시스템 플레이어"),
    FILMROOM_PREVIEW("Filmroom 预览", "Filmroom Preview", "Filmroom プレビュー", "Filmroom 미리보기"),
    FULLSCREEN_PREVIEW("全屏预览", "Fullscreen preview", "全画面プレビュー", "전체 화면 미리보기"),
    PLAY_LIVE("播放 Live", "Play Live", "Live を再生", "Live 재생"),
    EXPORT_DETAILS("导出详情", "Export details", "書き出し詳細", "내보내기 상세"),
    CLOSE_PREVIEW("关闭预览", "Close preview", "プレビューを閉じる", "미리보기 닫기"),
    PREV_PHOTO("上一张", "Previous photo", "前の写真", "이전 사진"),
    NEXT_PHOTO("下一张", "Next photo", "次の写真", "다음 사진"),
    MORE_ACTIONS("更多操作", "More actions", "その他の操作", "더 보기"),
    RECORDS_COUNT("%1\$d 条记录", "%1\$d records", "%1\$d 件の履歴", "기록 %1\$d개"),
    BATCH_COUNT("%1\$d 张", "%1\$d photos", "%1\$d 枚", "%1\$d장"),
    BATCH_SAVED_RATIO("%1\$d / %2\$d 张已保存", "%1\$d / %2\$d saved", "%1\$d / %2\$d 枚を保存済み", "%1\$d / %2\$d장 저장됨"),
    BATCH_PHOTO_INDEX("第 %1\$d 张", "Photo %1\$d", "%1\$d 枚目", "%1\$d번째 사진"),
    BATCH_ONLY_CURRENT("第 %1\$d 张 · 仅导出当前照片", "Photo %1\$d · Export this photo only", "%1\$d 枚目 · この写真のみ書き出し", "%1\$d번째 · 현재 사진만 내보내기"),
    WAITING("等待中", "Waiting", "待機中", "대기 중"),
    NO_SAVED_PHOTO("还没有已保存的照片", "No saved photo yet", "保存済みの写真はまだありません", "아직 저장된 사진이 없습니다"),
    EXPAND_PHOTOS("展开照片", "Expand photos", "写真を展開", "사진 펼치기"),
    COLLAPSE_PHOTOS("收起照片", "Collapse photos", "写真を閉じる", "사진 접기"),
    DELETE_RECORD("删除记录", "Delete record", "履歴を削除", "기록 삭제"),
    DELETE_BATCH("删除这组记录", "Delete batch", "このグループを削除", "이 그룹 삭제"),
    CANCEL_EXPORT("取消导出", "Cancel export", "書き出しを中止", "내보내기 취소"),
    CANCEL_REMAINING("取消剩余", "Cancel remaining", "残りを中止", "남은 작업 취소"),
    LIVE_EFFECT_HEADER("Live 动效", "Live effect", "Live エフェクト", "Live 효과"),
    STATIC_EXPORT_LOCKED(
        "选择观片台或取景器后可导出",
        "Choose Light table or Viewfinder to export",
        "ライトテーブルまたはファインダーを選ぶと書き出せます",
        "라이트 테이블 또는 뷰파인더를 선택하면 내보낼 수 있습니다"
    ),
    ZOOM_PHOTO("缩放照片", "Zoom photo", "写真を拡大・縮小", "사진 확대/축소"),
    REPLAY_LIVE("重播 Live", "Replay Live", "Live を再生", "Live 다시 재생"),
    SWITCHING_PHOTO("正在切换照片…", "Switching photo…", "写真を切り替え中…", "사진 전환 중…"),
    EXPORT_TIME("导出时间", "Exported", "書き出し時刻", "내보낸 시간"),
    CLOSE("关闭", "Close", "閉じる", "닫기"),
    PLAY_BATCH_CURRENT_LIVE("播放本组当前照片的 Live", "Play Live for current photo in batch", "グループの現在の写真を Live 再生", "이 그룹의 현재 사진 Live 재생"),
    PLAY_INDEX_LIVE("播放第 %1\$d 张 Live", "Play Live for photo %1\$d", "%1\$d 枚目を Live 再生", "%1\$d번째 사진 Live 재생"),
    VIEW_INDEX_PHOTO("查看第 %1\$d 张照片", "Preview photo %1\$d", "%1\$d 枚目の写真をプレビュー", "%1\$d번째 사진 미리보기"),
    PREVIEW_MODE_GROUP("预览模式", "Preview mode", "プレビューモード", "미리보기 모드"),
    ARCHIVED_RESTORE_ACCESS("恢复访问", "Restore access", "アクセスを復元", "액세스 복원"),
    LIVE_PAIR_MISSING_IN_SHEET(
        "未找到该 Live 原图的配对视频，请先在预览页关联原视频。",
        "Matching Live video not found. Link the original video in the preview first.",
        "元の Live 動画が見つかりません。先にプレビュー画面で元動画を関連付けてください。",
        "원본 Live 동영상을 찾을 수 없습니다. 미리보기 화면에서 원본 동영상을 먼저 연결해 주세요."
    );

    fun text(context: Context, vararg args: Any): String {
        val lang = L10n.language(context)
        val raw = when {
            lang.startsWith("en") -> en
            lang.startsWith("ja") -> ja
            lang.startsWith("ko") -> ko
            else -> zh
        }
        return if (args.isEmpty()) raw else String.format(Locale.forLanguageTag(lang), raw, *args)
    }
}
