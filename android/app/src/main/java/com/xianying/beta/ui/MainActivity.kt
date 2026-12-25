package com.xianying.beta.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.xianying.beta.data.db.AccessScope

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val container = (application as XianyingApp).container
        setContent { XianyingTheme { AppNav(container) } }
    }
}

/** 六页面纵向真链：welcome -> scan -> intent -> anchors -> preview / edit。 */
@Composable
fun AppNav(container: AppContainer) {
    val nav = rememberNavController()
    NavHost(navController = nav, startDestination = "welcome") {
        composable("welcome") {
            WelcomeScreen(container, onReady = { scope -> nav.navigate("scan/${scope.name}") })
        }
        composable("scan/{scope}") { entry ->
            val scope = AccessScope.valueOf(entry.arguments?.getString("scope") ?: AccessScope.FULL.name)
            ScanScreen(container, scope, onSearchable = {
                nav.navigate("intent") { launchSingleTop = true }
            })
        }
        composable("intent") {
            IntentScreen(container, onCreated = { projectId -> nav.navigate("anchors/$projectId") })
        }
        composable("anchors/{projectId}") { entry ->
            val projectId = entry.arguments?.getString("projectId").orEmpty()
            AnchorsScreen(
                container, projectId,
                onConfirm = { nav.navigate("preview/$it") },
                onEdit = { nav.navigate("edit/$it") },
            )
        }
        composable("preview/{projectId}") { entry ->
            val projectId = entry.arguments?.getString("projectId").orEmpty()
            PreviewScreen(container, projectId, onEdit = { nav.navigate("edit/$it") })
        }
        composable("edit/{projectId}") { entry ->
            val projectId = entry.arguments?.getString("projectId").orEmpty()
            EditScreen(
                container, projectId,
                onDone = {
                    nav.navigate("preview/$projectId") {
                        popUpTo("anchors/$projectId") { inclusive = true }
                    }
                },
                onBack = { nav.popBackStack() },
            )
        }
    }
}
