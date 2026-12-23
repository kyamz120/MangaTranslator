# Manga Dịch – dịch manga tiếng Nhật trên Android

Nút nổi 訳 → chụp màn hình → OCR tiếng Nhật (ngang + dọc) → Google Dịch → vẽ bản dịch đè lên đúng vị trí chữ gốc.

## Build
1. Cài **Android Studio** (bản Koala trở lên), mở thư mục `MangaTranslator`.
2. Project đã ghim **Gradle 8.13** (`gradle/wrapper`), khớp với AGP 8.13.2 + Kotlin 1.9.24; đừng nâng lên Gradle 9.x nếu chưa nâng cả AGP và Kotlin. Android Studio tự tải Gradle và thư viện. Nhấn **Run** để cài lên điện thoại (Android 8.0+).
3. Muốn file APK: *Build → Build App Bundle(s)/APK(s) → Build APK(s)*.

## Sử dụng
1. Mở app, chọn ngôn ngữ đích (Tiếng Việt / English) và bộ dịch.
2. Bấm **Bắt đầu**, cấp quyền *Hiển thị trên ứng dụng khác* và *Chụp màn hình*.
3. Mở app đọc manga, bấm nút đỏ 訳. Chạm vào bản dịch (hoặc bấm 訳 lần nữa) để tắt. Kéo nút để di chuyển.

## Hai cách kết nối Google Dịch
- **Offline (ML Kit)**: dùng mô hình dịch của Google ngay trên máy, miễn phí, cần mạng lần đầu để tải mô hình (~30 MB). Chất lượng Nhật→Việt ở mức đọc hiểu.
- **Google Cloud Translation API**: chính là Google Dịch online, dịch tốt hơn hẳn. Tạo key: Google Cloud Console → bật *Cloud Translation API* → *Credentials → Create API key* (nên giới hạn key cho Translation API). Có 500.000 ký tự miễn phí mỗi tháng, sau đó tính phí.

## Cách đọc chữ dọc
ML Kit Japanese nhận dạng được cả chữ dọc. App tự xác định hướng của mỗi khối chữ, ghép các cột dọc theo thứ tự **phải → trái**, chuẩn hoá dấu câu dọc (︒ ﹁ ﹂ …, gạch dài ー) và gộp các khối nằm sát nhau thành một bóng thoại. Chỉnh hằng số `MERGE_GAP` trong `BubbleOps.kt` nếu bóng thoại bị tách hoặc bị gộp nhầm.

## OCR nhiều lượt (chống sót chữ)
Mỗi lần bấm 訳, app chạy ML Kit nhiều lượt: nguyên màn hình, rồi từng ô cắt chồng lên nhau (phóng to, tăng tương phản, thêm bản đảo màu cho chữ trắng trên nền tối). Kết quả được khử trùng và gộp lại. Chậm hơn bản cũ vài giây. Chỉnh trong `JapaneseOcr.kt` (companion object):
- `OUTLINE_PASS = true`: lượt **tách viền trắng**. Ngầm chuyển ảnh sang xám,  chỉ giữ điểm sáng hơn `OUTLINE_THRESHOLD` (228, tương đương PTS: Brightness -100, Contrast 100, Legacy) thành nét đen trên nền trắng, nên chữ đen viền trắng độ phân giải thấp hiện rõ, nền tranh nhiễu biến mất. Ảnh này chỉ dùng để OCR, bản dịch vẫn vẽ lên ảnh màn hình gốc. Dính nền thì tăng ngưỡng, đứt nét thì giảm. Các bước xử lý ảnh nằm trong `ImagePrep.kt`.
- `OUTLINE_ROUNDS = 4`: ML Kit chỉ đọc 1-2 cột dọc mỗi lần nên lượt OUTLINE đọc, tô nền xoá các dòng đã đọc được rồi đọc lại, tối đa 4 vòng.
- `CONTRAST`, `BRIGHTNESS`: tương phản/độ sáng của lượt xám thường (ENHANCED).
- `INVERTED_PASS = false` (mặc định tắt) là lượt đảo màu cho chữ trắng trên nền tối; bật nếu cần.
- `MIN_CONF_EXTRA` (mặc định 0.15, vì chữ dọc manga thường chỉ đạt 0.2-0.4) tăng nếu bị rác (ô dịch hiện ở chỗ không có chữ), giảm nếu vẫn sót chữ.
- `MAX_SCALE`, `MAX_SIDE` chỉnh mức phóng to.

## Bố cục bản dịch (chống chồng ô)
`OverlayLayout.kt` quyết định vị trí và cỡ chữ: cắt chỗ hai ô giao nhau, rồi nới các ô hẹp (cột chữ dọc) vào khoảng trống xung quanh, không bao giờ đè lên ô khác. Chữ không bị bẻ giữa từ nếu còn chỗ. Logic này không phụ thuộc Android nên test được trên JVM.

## Thứ tự đọc
Các bóng thoại được xếp theo hàng từ trên xuống, trong mỗi hàng đi từ phải sang trái (manga Nhật), rồi mới gửi đi dịch, nên Gemini hiểu đúng mạch hội thoại. Với truyện đọc trái sang phải, đặt `RIGHT_TO_LEFT = false` trong `BubbleOps.kt`.

## Cách gửi cho Gemini
App gửi toàn bộ văn bản quét được trong một lần gọi, mỗi bóng thoại là một đối tượng JSON riêng: `id`, `text`, `orientation` (vertical/horizontal), vị trí `x/y/w/h` theo % trang, kèm hướng đọc của trang. Gemini tự xác định thứ tự đọc từ vị trí và hướng đọc, rồi trả `[{id, translation}]`; app ghép về đúng bóng thoại theo `id` nên thứ tự trả về không quan trọng. Thiếu id hoặc không chịu dịch thì tự thử lại, hết lượt thử thì chuyển sang dịch offline. Nếu bạn muốn, chỉnh prompt trong `GeminiTranslator.callOnce` (`Translator.kt`).

## Gemini đọc ảnh (khuyên dùng khi OCR bỏ sót chữ dọc)
Chọn bộ dịch **Gemini đọc ảnh**: app gửi nguyên ảnh chụp màn hình (thu nhỏ cạnh dài tối đa 1600px, JPEG) cho Gemini. Gemini tự tìm các vùng chữ tiếng Nhật (gộp các cột dọc, bỏ furigana khỏi nội dung, bỏ chữ giao diện Facebook), trả về khung `box_2d` (chuẩn hoá 0..1000) và bản dịch từng vùng. Không dùng ML Kit OCR ở chế độ này. Nếu Gemini lỗi thì tự quay về OCR + dịch offline. Lưu ý: ảnh chụp màn hình được gửi lên Google. Prompt nằm trong `GeminiVision.kt`.

## Lọc an toàn của Gemini
Cả hai chế độ Gemini gửi `safetySettings` với ngưỡng thấp nhất (`BLOCK_NONE`) cho 4 nhóm lọc chỉnh được, để manga bạo lực/ngôn từ mạnh ít bị chặn nhầm. Bộ lọc cố định của Google và việc model tự từ chối thì không tắt được. Khi bị chặn, app báo rõ "Gemini từ chối nội dung này (bị lọc an toàn: …)" rồi tự quay về dịch offline. Logic nằm trong `GeminiSafety.kt`.

## Giới hạn
- Bản dịch là ảnh tĩnh: khi cuộn/lật trang cần bấm 訳 lại.
- App dùng `FLAG_SECURE` (một số app đọc truyện trả phí) sẽ cho ảnh đen.
- Chữ viết tay, chữ hiệu ứng (SFX) và chữ rất nhỏ nhận dạng kém.

## Debug OCR
Công tắc **Lưu file zip kiểm tra** (màn hình chính hoặc menu bấm giữ nút 訳, mặc định bật): khi bật, mỗi lần bấm 訳, app lưu vào thư mục **Download/MangaDebug** (Android 10+; Android 8-9: `Android/data/<package>/files/debug`): ảnh chụp (`00-screen`), ảnh sau tiền xử lý của từng lượt/ô (`tileN-enhanced|outline`) và `*-report.txt` ghi từng dòng chữ ML Kit đọc được ở mỗi lượt, vùng nào bị lọc/gộp, kết quả cuối. Dùng để biết OCR hỏng ở bước nào. Tắt công tắc khi dùng bình thường (đỡ chậm).

## Lọc rác sau OCR
`toBubbles` bỏ: furigana (dòng kana ngắn nhỏ hơn `FURIGANA_RATIO` = 0.6 lần dòng chính; khung chữ vẫn che cả furigana), chữ nhỏ hơn `MIN_CHAR_SIZE` = 22px (nút, biểu tượng), và chữ giao diện lẫn Latin/số (`571`, `018`, `m.facebook.com`). Điều chỉnh các hằng số này trong `JapaneseOcr.kt` nếu lọc nhầm.

## Chữ nhỏ bị sót ở đầu/cuối cột dọc (chế độ Gemini kết hợp)
Nguyên nhân thực tế (đo trên báo cáo debug): ML Kit **có đọc được** cột nhỏ như "领域" hay đuôi cột "宝藏吗?" ở một lượt phụ, nhưng bước khử trùng (`BubbleOps.dedupe`) chỉ giữ bản điểm cao nhất rồi vứt các bản trùng, dù bản bị vứt thấy rộng hơn. Hai cách khắc phục, đều không đổi số lượng hay danh tính các khung nên không ảnh hưởng ô khác:
- `BubbleOps.growVertical` (bật bằng `JapaneseOcr.GROW_BOXES`): sau khi gộp xong, nới cạnh khung chữ **dọc** theo các bản trùng của lượt nguyên ảnh + ENHANCED (bỏ lượt OUTLINE nhiều rác) nếu chung nội dung với khung. Mỗi cạnh chỉ nới khi vượt >= 0.5 (ngang) / 0.8 (dọc) cỡ chữ và không quá 2.2 / 3.0 cỡ chữ (quá mức thường là bóng thoại bên cạnh nên bỏ cả ứng viên). Hằng số `GROW_*` nằm trong `BubbleOps.kt`; báo cáo debug ghi từng khung được nới ("mở rộng khung [..] → [..]").
- `GeminiHybrid.TAIL_MARGIN`: ảnh cắt của khung chữ dọc chừa thêm 2 cỡ chữ ở đáy, tô xanh nhạt; prompt (quy tắc 7) dặn Gemini chỉ đọc dải xanh nếu là đuôi nối tiếp của cột cuối. Đặt `0f` nếu thấy Gemini đọc lấn sang chữ của ô bên dưới.
Không làm: hạ `MIN_CHAR_SIZE`/`MIN_CONF_EXTRA` hay nới khung chữ ngang, vì dễ kéo rác/chữ ô khác vào.

## Cắt cột chữ dọc (`ColumnFinder.kt`)
App tự tìm từng cột chữ viền trắng (mặt nạ ngưỡng 228 → thành phần liên thông → bỏ khung tranh, giao diện, furigana → gom theo chiều dọc). Thử thực tế cho thấy ML Kit gần như không đọc được ảnh cắt một cột (`COLUMN_OCR = false` mặc định), nhưng việc **định vị** cột rất tốt: ở chế độ "Gemini kết hợp" các cột được gộp thành khối và dùng trực tiếp làm khung, rồi Gemini đọc + dịch. Giới hạn: chữ ngang (tiêu đề) không đi qua đây mà dựa vào ML Kit.

**Chặn nét vẽ bị nhận nhầm thành cột:** cột tìm theo hình học nên vệt vẽ dài và hẹp (áo choàng, dây đai…) cũng lọt vào. `ColumnFinder.find` nhận thêm danh sách dòng OCR (`ocrLines`, do `JapaneseOcr` gom từ các khối ML Kit đã qua bộ lọc) và `requireOcrLine` chỉ giữ cột có ít nhất một dòng OCR nằm trong hoặc sát nó (vùng cột nới `OCR_NEAR = 0.5` cỡ chữ; dòng phải có `OCR_MIN_INSIDE = 0.3` diện tích nằm trong vùng đó). Cột bị loại được ghi vào `report.txt`. Đánh đổi: cột chữ thật mà ML Kit không đọc được dòng nào ở quanh nó cũng bị loại; nếu thấy mất cột, tăng hai hằng số trên hoặc bỏ tham số `ocrLines` ở chỗ gọi trong `JapaneseOcr.recognize`.

## Gemini kết hợp (`GeminiHybrid.kt`)
Chọn "Gemini kết hợp" ở màn hình chính (cần Gemini API key). Luồng: OCR + `ColumnFinder` của app xác định vị trí từng khung chữ → app cắt ảnh từng khung (cạnh dài 200-640px) + một ảnh toàn trang thu nhỏ (900px) → **một lần gọi Gemini** đọc nguyên văn và dịch tất cả khung (kèm OCR thô làm gợi ý) → ô dịch vẽ đúng toạ độ do app tính. Gemini để trống khung nào không phải chữ truyện (giao diện, rác OCR) thì khung đó bị bỏ. Lỗi mạng/hết lượt thì tự dịch offline từ OCR. Chỉ ảnh cắt và ảnh toàn trang thu nhỏ được gửi lên Google. Khung nào OCR không tìm thấy thì không được dịch (khác với "Gemini đọc ảnh", nơi Gemini tự tìm).

## Báo cáo debug (một file zip)
Mỗi lần dịch, app ghi **một file** `Download/MangaDebug/<thời gian>-debug.zip` rồi hiện thông báo kèm kích thước thật đọc lại từ file (nếu ghi lỗi hoặc thiếu byte, thông báo nói rõ). Bên trong: `report.txt` (thời gian từng lượt, chữ ML Kit đọc ở từng vòng, các cột tìm được, khung gửi Gemini; ở chế độ kết hợp: kích thước ảnh gửi, mã HTTP, độ trễ, token vào/ra, phản hồi thô, từng khung "OCR thô → Gemini đọc → dịch" kèm khung bị bỏ/thiếu), `01-columns` (ảnh chụp vẽ các cột tìm được, nhãn c0, c1…), `99-final-boxes` (khung cuối, nhãn #1, #2… khớp với báo cáo), `gem-crop1…N` (đúng ảnh cắt gửi Gemini), `00-screen` (ảnh chụp gốc) và ảnh tiền xử lý từng ô. Chỉ cần gửi file zip này.

## Truyện tiếng Trung giản thể

Trong màn hình chính chọn **Ngôn ngữ truyện: Tiếng Trung giản thể** (và bỏ chọn "Đọc từ phải sang trái"
nếu là manhua đọc trái sang phải), rồi bấm **Dừng** và **Bắt đầu** lại để áp dụng.
App dùng bộ nhận dạng chữ Trung của ML Kit (`text-recognition-chinese`) và prompt Gemini riêng.
Ở chế độ "Gemini kết hợp", Gemini còn liệt kê thêm chữ mà app bỏ sót (tắt bằng
`GeminiHybridTranslator.RECOVER_MISSED = false`).
