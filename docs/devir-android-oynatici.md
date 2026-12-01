# Devir notu: Android oynatıcısı (`android-oynatici` dalı)

Bu dal, masaüstü oynatıcısındaki özellikleri Android telefon ve TV'deki yerel
oynatıcıya (Media3 / ExoPlayer) taşıyor. Kod yazıldı ama **hiç derlenmedi**:
yazıldığı bilgisayarda Android SDK yoktu. İlk iş derleyip hataları düzeltmek.

## Nasıl derlenir

- **CI:** Bu dalı `zersjs/ozgurceizle`'ye PR olarak açınca `.github/workflows/android.yml`
  APK'yı derler ve `android-test-apk` adıyla ekler. Hatalar orada görünür.
  Bu APK hata ayıklama anahtarıyla imzalı: telefondaki sürümün üstüne kurulmaz,
  önce kaldırmak gerekir (izleme geçmişi ve listeler silinir; önce Ayarlar >
  Cihazlar arası taşı > Dosya ile yedek alın).
- **Yerelde:** JDK 17 + Android SDK (compileSdk `build.gradle.kts`'te) + NDK, sonra
  `npx tauri android build --apk --target aarch64` ya da `npx tauri android dev`.

Web tarafı (`npm run typecheck`) temiz.

## Yapılanlar

Değişen dosyalar: `PlayerActivity.kt` (baştan yazıldı), `MainActivity.kt`,
`AndroidManifest.xml`, `web/src/nativePlayer.ts`, `web/src/lists.ts`, `web/src/profiles.ts`.

1. **Yeni denetimler.** PlayerView'in kendi çubuğu kapalı (`useController = false`);
   kodla çizilen alt çubuk: başlık ve bölüm satırı, zaman çubuğu, büyük −10 / oynat / +10,
   "Ses ve altyazı", "Hız", "Listeye ekle", "Ayarlar", "Küçük ekran" (yalnız telefon),
   "Sonraki bölüm". Oynarken 4 sn sonra gizlenir. Kumandada her yön tuşu çubuğu açar;
   çubuk kapalıyken sol/sağ ±10 sn. Geri sırasıyla panel → bilgi ekranı → geri sayım →
   çubuk → çıkış. Etkinlik `ComponentActivity`'ye geçti (targetSdk 37'de KEYCODE_BACK
   artık gelmiyor, `OnBackPressedDispatcher` kullanılıyor).
2. **Ses ve altyazı paneli + hız.** Solda kaynaklar (konum korunur) ve akışın ses
   izleri, sağda altyazılar. Hız 0.5–2×; profil ve içerik türü başına
   `ozgurceizle.playbackRate.v1` ile hatırlanır (sayfaya `__ozNativeRate` ile bildirilir).
   Menü tuşu bu paneli açar.
3. **Ses ayarları.** Yükseltme %125/%150/%200 (`LoudnessEnhancer`), gece modu
   (`DynamicsProcessing`, yalnız Android 9+). Cihaz başına (SharedPreferences "player").
4. **Bilgi ekranı ve geri sayım.** 5 sn duraklatınca başlık, bölüm, açıklama.
   Son 30 sn'de sıradaki bölüm kartı, 10 sn geri sayım, "Şimdi oynat" / "İptal".
   Art arda 3 otomatik geçişten sonra "Hâlâ izliyor musun?" (sayı yük → `requestNext(count)`
   → yük ile taşınır). Not: eskiden her tuş geri sayımı durduruyordu, artık yalnız İptal ve Geri.
5. **Girişi atla.** Elle işaretlenmiş giriş (`intro.ts` `introFor`) yükte gelir.
   Masaüstünün otomatik giriş bulucusu Android'e taşınmadı.
6. **Listeye ekle.** Listeler yükte gelir, seçim `__ozNativeToggleList` ile sayfada uygulanır.
7. **Resim içinde resim** (telefon, Android 8+). Düğmeyle, uygulamadan çıkınca
   (API 26–30 `onUserLeaveHint`, 31+ `setAutoEnterEnabled`). PiP penceresinde
   oynat/duraklat düğmeleri yok.
8. **Görüntü.** Parlaklık siyah katmanla (%85…%40); "Karanlık sahne" siyahları biraz
   açan beyaz katman + telefonda en yüksek ekran parlaklığı (gerçek gama eğrisi değil).
   Ekran görüntüsü `PixelCopy` ile, Android 10+ Resimler/Özgürce İzle'ye kaydedilir.

## Derlenmeme riski olan yerler (önce bunlara bakın)

- `createNightMode`: `DynamicsProcessing` yapıcılarının argüman sırası ezberden
  (`MbcBand` 11, `Limiter` 8, `Config.Builder` 9 argüman). Çalışma anında `runCatching`
  içinde ama yanlış imza derlemeyi bozar.
- `ComponentActivity`'de `onPictureInPictureModeChanged(Boolean, Configuration)` ve
  `onUserLeaveHint()` geçersiz kılınabilir olmalı (activity 1.10.x).
- `currentTracks.groups.forEachIndexed`: Guava `ImmutableList`'in derleme yolunda olduğu varsayılıyor.
- `saveScreenshot` için NewApi lint uyarısı çıkabilir (SDK denetiminden sonra lambda içinde).

## Denenmesi gerekenler

- Kumandayla bütün düğmelere odak gidiyor mu, Geri sırası doğru mu (Android TV).
- Kaynak değiştirince ve bağlantı yenilenince konum korunuyor mu.
- PiP'deyken uygulama başlatıcıdan yeniden açılınca ne oluyor (PlayerActivity
  MainActivity'yle aynı görevde, `taskAffinity` yok).
- Ekran görüntüsü donanım çözücülü videoda bazı cihazlarda boş/başarısız olabilir.
- Gece modu ve %200 yükseltme gerçek cihazda ses bozmadan çalışıyor mu.
