package org.matrixgeo.ui

import androidx.activity.compose.BackHandler
import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.TopAppBarScrollBehavior
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.res.painterResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.matrixgeo.R
import org.matrixgeo.matrix.Profile
import org.matrixgeo.matrix.Role

/** Экран после входа; сверка и ключ восстановления идут диалогами поверх любого раздела. */
@Composable
fun HomeScreen(vm: MainViewModel, profile: Profile) {
    val snackbar = rememberNotices(vm)
    when (profile.role) {
        Role.SENDER -> SenderHome(vm, profile, snackbar)
        Role.OBSERVER -> ObserverHome(vm, profile, snackbar)
    }
    VerificationDialogs(vm, profile)
    RecoveryKeyDialog(vm)
}

private enum class SenderPage(val title: String) {
    SHARE("Трансляция"),
    SETTINGS("Настройки"),
    DEBUG("Отладка"),
}

/** У отправителя один рабочий экран, поэтому без нижней панели: настройки открываются значком. */
@Composable
private fun SenderHome(vm: MainViewModel, profile: Profile, snackbar: SnackbarHostState) {
    var page by rememberSaveable { mutableStateOf(SenderPage.SHARE) }
    val back = { page = if (page == SenderPage.DEBUG) SenderPage.SETTINGS else SenderPage.SHARE }
    BackHandler(enabled = page != SenderPage.SHARE, onBack = back)
    val scroll = pageScrollBehavior(page)

    Scaffold(
        modifier = Modifier.nestedScroll(scroll.nestedScrollConnection),
        topBar = {
            TopAppBar(
                title = { Text(page.title) },
                navigationIcon = { if (page != SenderPage.SHARE) BackButton(back) },
                actions = {
                    if (page == SenderPage.SHARE) {
                        IconButton(onClick = { page = SenderPage.SETTINGS }) {
                            Icon(painterResource(R.drawable.ms_settings), contentDescription = "Настройки")
                        }
                    }
                },
                scrollBehavior = scroll,
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        when (page) {
            SenderPage.SHARE -> ShareScreen(vm, padding, onOpenSettings = { page = SenderPage.SETTINGS })
            SenderPage.SETTINGS -> SettingsScreen(vm, profile, padding, onOpenDebug = { page = SenderPage.DEBUG })
            SenderPage.DEBUG -> DebugScreen(vm, profile, padding)
        }
    }
}

private enum class Tab(val label: String, @param:DrawableRes val icon: Int) {
    MAP("Карта", R.drawable.ms_map),
    HISTORY("История", R.drawable.ms_history),
    SETTINGS("Настройки", R.drawable.ms_settings),
}

@Composable
private fun ObserverHome(vm: MainViewModel, profile: Profile, snackbar: SnackbarHostState) {
    var tab by rememberSaveable { mutableStateOf(Tab.MAP) }
    // Отладка открывается из настроек и закрывается при переходе на любую вкладку.
    var debug by rememberSaveable { mutableStateOf(false) }
    val open = { t: Tab ->
        tab = t
        debug = false
    }
    BackHandler(enabled = tab != Tab.MAP || debug) {
        if (debug) debug = false else tab = Tab.MAP
    }
    val scroll = pageScrollBehavior(if (debug) null else tab)

    Scaffold(
        modifier = Modifier.nestedScroll(scroll.nestedScrollConnection),
        topBar = {
            // Карта уходит под строку состояния, верхней панели у неё нет.
            when {
                debug -> TopAppBar(
                    title = { Text("Отладка") },
                    navigationIcon = { BackButton { debug = false } },
                    scrollBehavior = scroll,
                )

                tab != Tab.MAP -> TopAppBar(title = { Text(tab.label) }, scrollBehavior = scroll)
            }
        },
        bottomBar = {
            NavigationBar {
                for (t in Tab.entries) {
                    NavigationBarItem(
                        selected = tab == t,
                        onClick = { open(t) },
                        icon = { Icon(painterResource(t.icon), contentDescription = null) },
                        label = { Text(t.label) },
                    )
                }
            }
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        when {
            debug -> DebugScreen(vm, profile, padding)

            tab == Tab.MAP -> MapScreen(
                vm,
                PaddingValues(bottom = padding.calculateBottomPadding()),
                onOpenSettings = { open(Tab.SETTINGS) },
            )

            tab == Tab.HISTORY -> HistoryScreen(vm, padding)

            else -> SettingsScreen(vm, profile, padding, onOpenDebug = { debug = true })
        }
    }
}

/**
 * Панель закрашивается, когда под неё уходит прокрученный список. Состояние
 * прокрутки своё у каждой страницы: с общим панель осталась бы закрашенной после
 * перехода с прокрученных настроек на короткий экран.
 */
@Composable
private fun pageScrollBehavior(page: Any?): TopAppBarScrollBehavior =
    key(page) { TopAppBarDefaults.pinnedScrollBehavior() }

@Composable
private fun BackButton(onBack: () -> Unit) {
    IconButton(onClick = onBack) {
        Icon(painterResource(R.drawable.ms_arrow_back), contentDescription = "Назад")
    }
}

/**
 * Итог разового действия, который не виден на экране сам (ошибка запроса точки,
 * записанный GPX), уходит в Snackbar один раз.
 */
@Composable
private fun rememberNotices(vm: MainViewModel): SnackbarHostState {
    val snackbar = remember { SnackbarHostState() }
    val notice by vm.notice.collectAsStateWithLifecycle()
    LaunchedEffect(notice) {
        val n = notice ?: return@LaunchedEffect
        val result = snackbar.showSnackbar(n.text, actionLabel = n.retry?.let { "Повторить" })
        vm.noticeShown()
        if (result == SnackbarResult.ActionPerformed) n.retry?.invoke()
    }
    return snackbar
}
