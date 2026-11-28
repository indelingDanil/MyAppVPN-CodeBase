package com.myappvpn.util

import android.content.pm.PackageManager

/**
 * Curated list of Russian apps (banks, Госуслуги, Yandex, VK, marketplaces, operators, media)
 * that the "Российские приложения без VPN" toggle routes outside the tunnel.
 *
 * Package names were verified 2026-11 against Google Play (`play.google.com/store/apps/details?id=…`
 * returns the app) or, for apps pulled from Google Play under sanctions, APKPure
 * (`apkpure.com/x/<pkg>` answers 200/410 "removed" for a real package vs 404 for an unknown one).
 * Sources: GP = Google Play, AP = APKPure. Only packages we're confident about are listed.
 */
object RussianApps {

    /** Exact package names. */
    val PACKAGES: Set<String> = setOf(
        // ── Banks / payments ───────────────────────────────────────────────
        "ru.sberbankmobile",                       // СберБанк Онлайн (AP)
        "com.idamob.tinkoff.android",              // Т-Банк (Тинькофф) (AP)
        "ru.tinkoff.investing",                    // Т-Инвестиции (AP)
        "ru.tinkoff.sme",                          // Т-Бизнес (AP)
        "ru.vtb24.mobilebanking.android",          // ВТБ Онлайн (AP)
        "ru.vtb.invest",                           // ВТБ Мои Инвестиции (AP)
        "ru.alfabank.mobile.android",              // Альфа-Банк (AP)
        "ru.alfadirect.app",                       // Альфа-Инвестиции (AP)
        "ru.gazprombank.android.mobilebank.app",   // Газпромбанк (AP)
        "ru.raiffeisennews",                       // Райффайзен Онлайн (GP)
        "ru.rshb.dbo",                             // Россельхозбанк (GP)
        "ru.sovcomcard.halva.v1",                  // Халва / Совкомбанк (AP)
        "ru.mts.money",                            // МТС Банк / МТС Деньги (AP)
        "ru.letobank.Prometheus",                  // Почта Банк (ex-Лето Банк) (AP)
        "ru.ozon.fintech.finance",                 // Озон Банк (AP)
        "ru.yoo.money",                            // ЮMoney (AP)
        "ru.nspk.mirpay",                          // Mir Pay (НСПК) (AP)
        "ru.nspk.sbpay",                           // СБПэй (НСПК) (AP)
        "ru.akbars.mobile",                        // Ак Барс Банк (AP)
        "ru.homecredit.mycredit",                  // Хоум Банк (AP)
        "ru.rosbank.android",                      // Росбанк (AP)
        "logo.com.mbanking",                       // ПСБ (AP)
        "ru.domclick.mortgage",                    // Домклик (AP)
        "com.yandex.bank",                         // Яндекс Пэй / Банк (GP)

        // ── Госуслуги и госсервисы ─────────────────────────────────────────
        "ru.rostel",                               // Госуслуги (GP)
        "ru.gosuslugi.auto",                       // Госуслуги Авто (GP)
        "ru.fns.lkfl",                             // Налоги ФЛ (ФНС) (GP)
        "ru.mos.app",                              // Моя Москва / mos.ru (AP)
        "ru.mos.polls",                            // Активный гражданин (AP)
        "ru.mosgorpass",                           // Московский транспорт (GP)
        "ru.rzd.pass",                             // РЖД Пассажирам (GP)

        // ── Yandex ─────────────────────────────────────────────────────────
        "ru.yandex.searchplugin",                  // Яндекс с Алисой / Старт (GP)
        "com.yandex.browser",                      // Яндекс Браузер (GP)
        "ru.yandex.yandexmaps",                    // Яндекс Карты (GP)
        "ru.yandex.yandexnavi",                    // Яндекс Навигатор (GP)
        "ru.yandex.taxi",                          // Яндекс Go / Такси (GP)
        "ru.foodfox.client",                       // Яндекс Еда (GP)
        "com.yandex.lavka",                        // Яндекс Лавка (GP)
        "ru.yandex.music",                         // Яндекс Музыка (GP)
        "ru.beru.android",                         // Яндекс Маркет (GP)
        "ru.yandex.disk",                          // Яндекс Диск (GP)
        "ru.yandex.mail",                          // Яндекс Почта (GP)
        "ru.yandex.translate",                     // Яндекс Переводчик (GP)
        "ru.yandex.weatherplugin",                 // Яндекс Погода (GP)
        "ru.yandex.metro",                         // Яндекс Метро (GP)
        "ru.yandex.rasp",                          // Яндекс Электрички (GP)
        "ru.kinopoisk",                            // Кинопоиск (GP)
        "ru.auto.ara",                             // Авто.ру (GP)

        // ── Marketplaces, retail, delivery, taxi ───────────────────────────
        "ru.ozon.app.android",                     // Ozon (GP)
        "com.wildberries.ru",                      // Wildberries (GP)
        "com.avito.android",                       // Авито (AP)
        "ru.megamarket.marketplace",               // Мегамаркет (GP)
        "com.lamoda.lite",                         // Lamoda (GP)
        "ru.instamart",                            // Купер (СберМаркет) (AP)
        "ru.sbcs.store",                           // Самокат (GP)
        "com.deliveryclub",                        // Маркет Деливери (ex-Delivery Club) (GP)
        "com.citymobil",                           // Ситимобил (GP)
        "ru.pyaterochka.app.browser",              // Пятёрочка (GP)
        "ru.perekrestok.app",                      // Перекрёсток (GP)
        "ru.tander.magnit",                        // Магнит (GP)
        "ru.vkusvill",                             // ВкусВилл (GP)
        "ru.hh.android",                           // hh.ru (GP)
        "ru.cian.main",                            // Циан (GP)
        "ru.tutu.tutu_emp",                        // Туту.ру (GP)
        "ru.dublgis.dgismobile",                   // 2ГИС (GP)

        // ── VK / Mail.ru / social ──────────────────────────────────────────
        "com.vkontakte.android",                   // ВКонтакте (GP)
        "com.vk.im",                               // VK Мессенджер (GP)
        "com.vk.vkvideo",                          // VK Видео (GP)
        "com.uma.musicvk",                         // VK Музыка (GP)
        "ru.ok.android",                           // Одноклассники (GP)
        "ru.mail.mailapp",                         // Почта Mail.ru (GP)
        "ru.mail.cloud",                           // Облако Mail.ru (GP)
        "ru.zen.android",                          // Дзен (GP)
        "ru.oneme.app",                            // MAX (GP)
        "ru.vk.store",                             // RuStore (AP)

        // ── Operators ──────────────────────────────────────────────────────
        "ru.mts.mymts",                            // Мой МТС (GP)
        "ru.beeline.services",                     // Мой Билайн (GP)
        "ru.megafon.mlk",                          // МегаФон (AP)
        "ru.tele2.mytele2",                        // Мой T2 (Tele2) (GP)
        "ru.yota.android",                         // Yota (AP)

        // ── Video / music ──────────────────────────────────────────────────
        "ru.rutube.app",                           // Rutube (AP)
        "ru.ivi.client",                           // Иви (GP)
        "ru.more.play",                            // Okko (GP)
        "ru.rt.video.app.mobile",                  // Wink (GP)
        "ru.mts.mtstv",                            // KION (МТС) (GP)
        "ru.mts.music.android",                    // KION Музыка (МТС Музыка) (GP)
        "ru.start.androidmobile",                  // START (GP)
        "com.zvooq.openplay",                      // Звук (Сбер) (GP)
        "ru.sberbank.spasibo",                     // СберСпасибо (AP)
    )

    /**
     * Prefixes owned by a single Russian publisher, so every app under them is theirs (e.g. the
     * many small Yandex/Sber/Т-Банк apps). Deliberately narrow: no generic "ru." and nothing that
     * could match a third-party browser or VPN.
     */
    val PREFIXES: List<String> = listOf(
        "ru.sberbank",      // ru.sberbankmobile, ru.sberbank.*  (Сбер)
        "ru.yandex.",       // Yandex
        "com.yandex.",      // Yandex
        "ru.tinkoff.",      // Т-Банк
        "ru.vtb24.",        // ВТБ
        "ru.alfabank.",     // Альфа-Банк
        "ru.gosuslugi.",    // Госуслуги
        "ru.nspk.",         // НСПК (Mir Pay, СБП)
        "com.vkontakte.",   // VK
        "com.vk.",          // VK
        "ru.mts.",          // МТС
    )

    fun matches(packageName: String): Boolean =
        packageName in PACKAGES || PREFIXES.any { packageName.startsWith(it) }

    /**
     * Browsers among the Russian apps: UNCHECKED by default (they stay in the VPN — Russian sites
     * in them go direct anyway via the Xray RU-sites rule); the user may tick them. Yandex Browser
     * builds (lite / beta / alpha …) are matched as `com.yandex.browser.*`.
     */
    val BROWSERS: Set<String> = setOf(
        "com.yandex.browser",       // Яндекс Браузер (+ .lite, .beta, .alpha by prefix)
        "ru.yandex.searchplugin",   // Яндекс с Алисой — includes the browser
    )

    fun isBrowser(packageName: String): Boolean =
        packageName in BROWSERS || packageName.startsWith("com.yandex.browser.")

    /**
     * Whether a detected Russian app goes without VPN given the user's choice: [userExcluded] =
     * unticked (stays in the VPN), [userIncluded] = ticked (needed only for browsers, which are
     * unticked by default). Unticked wins if a package is in both.
     */
    fun isBypassed(packageName: String, userExcluded: Set<String>, userIncluded: Set<String>): Boolean = when {
        packageName in userExcluded -> false
        packageName in userIncluded -> true
        else -> !isBrowser(packageName)
    }

    /** Pure filter, unit-tested. Never returns [ownPackage]. */
    fun filterRussian(installed: Iterable<String>, ownPackage: String): Set<String> =
        installed.filterTo(LinkedHashSet()) { it != ownPackage && matches(it) }

    /**
     * Installed packages recognised as Russian. One PackageManager IPC (QUERY_ALL_PACKAGES is
     * already declared for split tunneling); call off the main thread.
     */
    fun findInstalled(pm: PackageManager, ownPackage: String): Set<String> = try {
        filterRussian(pm.getInstalledApplications(0).map { it.packageName }, ownPackage)
    } catch (e: Exception) {
        emptySet()
    }
}
