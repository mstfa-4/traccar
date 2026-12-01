/*
 * Copyright 2026 Anton Tananaev (anton@traccar.org)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.traccar.api;

import jakarta.inject.Singleton;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerResponseContext;
import jakarta.ws.rs.container.ContainerResponseFilter;

/*
 * تمام پاسخ‌های REST API هرگز نباید کش شوند.
 *
 * زمینه: استقرار این سرور پشت CDN است (لبه‌های WCDN با سیاست «SMART») و CDN
 * برای پاسخ‌هایی که هدر Cache-Control ندارند رفتار کش پیش‌فرض (heuristic)
 * اجرا می‌کند؛ حتی پاسخ‌های خطا (۴۰۱ Unauthorized و ۴۰۴ Not Found) نیز در
 * کش منفی لبه ذخیره می‌شدند و بعداً به کاربرانِ واردشده خدمت داده می‌شدند.
 * نتیجه‌ی مشاهده‌شده:
 *   ۱) خطای HTTP 401 روی تمام صفحات (مثلاً /api/devices و /api/alerts/{id}/read)
 *      در حالی که کاربر واقعاً وارد شده است؛
 *   ۲) نمایش وضعیت «آفلاین یا خاموش» برای همه دستگاه‌ها به‌دلیل سرو گرفتن
 *      یک عکس‌العمل قدیمی (stale) از /api/devices توسط لبه CDN.
 *
 * همین الگو قبلاً دو بار در این پروژه دیده شده است: پاسخ ۴۰۵ مبنای WebSocket
 * که در کش منفی CDN گیر کرده بود (AsyncSocketServlet) و ۴۰۴ فهرست فایل‌های
 * Loading که با no-store رفع شد (LoadingResource). این فیلتر همان درمان را
 * به‌صورت سراسری روی همه پاسخ‌های /api اعمال می‌کند تا CDN و مرورگر هیچ‌گاه
 * پاسخ‌های API را ذخیره نکنند.
 *
 * توجه: این فیلتر از داخل Jersey فقط پاسخ‌های /api/* را پوشش می‌دهد؛ فایل‌های
 * استاتیک برنامه وب همچنان با مقدار web.cacheControl (پیش‌فرض max-age=3600)
 * سرو می‌شوند که برای فایل‌های hashدار مطلوب است.
 */
@Singleton
public class ApiResponseCacheFilter implements ContainerResponseFilter {

    private static final String NO_STORE = "no-store, no-cache, must-revalidate, max-age=0";

    @Override
    public void filter(ContainerRequestContext requestContext, ContainerResponseContext responseContext) {
        if (!responseContext.getHeaders().containsKey("Cache-Control")) {
            responseContext.getHeaders().add("Cache-Control", NO_STORE);
            responseContext.getHeaders().add("Pragma", "no-cache");
            /*
             * پاسخ‌های API وابسته به کوکی نشست هستند؛ این هدر به کش‌های اشتراکی
             * (CDN/پراکسی) می‌گوید نسخه‌ی مشترک برای همه‌ی کاربران ذخیره نکنند.
             */
            responseContext.getHeaders().add("Vary", "Cookie, Authorization");
        }
    }

}
