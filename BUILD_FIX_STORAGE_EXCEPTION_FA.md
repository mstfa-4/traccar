# اصلاح خطای کامپایل Java در نقشه‌های آفلاین

خطای لاگ دوم مربوط به این دو فراخوانی در `OfflineMapResource.checkAdministrator()` بود:

- `permissionsService.checkAdmin(userId)`
- `permissionsService.getUser(userId)`

هر دو متد `StorageException` پرتاب می‌کنند و این exception از نوع checked است. اصلاح:

1. افزودن `import org.traccar.storage.StorageException;`
2. تغییر امضای متد به `private void checkAdministrator() throws StorageException`

متدهای `upload`، `download` و `remove` از قبل `throws Exception` دارند و این استثنا را بدون تغییر رفتار به لایه JAX-RS واگذار می‌کنند.

## اعتبارسنجی

- سورس اصلاح‌شده کنترل شد و امضای متد/واردات موجود است.
- ZIP نهایی از نظر ساختار آرشیو آزمایش شد.
- بیلد کامل Gradle در این محیط اجرا نشده است؛ بنابراین ممکن است پس از رفع این دو خطا، خطای کامپایل دیگری در مرحله بعد آشکار شود.
