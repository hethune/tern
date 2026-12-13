package dev.surgebridge.app

import android.content.Intent
import dev.surgebridge.app.data.ProfileStore
import dev.surgebridge.core.AppOverride
import java.io.File
import java.io.ByteArrayOutputStream
import android.net.Uri
import android.net.VpnService
import android.os.Bundle
import android.os.SystemClock
import android.view.WindowManager
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import dev.surgebridge.app.runtime.CoreController
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Locale

/** Read-only navigation in installed apps with the user's saved routing and selectors. */
@RunWith(AndroidJUnit4::class)
class RealAppsTest {
    data class Target(val name: String, val pkg: String, val url: String?)
    @Test fun observeRoutes() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val ctx = inst.targetContext
        val device = UiDevice.getInstance(inst)
        fun report(s: String) = inst.sendStatus(0, Bundle().apply { putString("appCheck", s) })
        val chrome = "com.android.chrome"
        val pm = ctx.packageManager
        val installed = pm.getInstalledApplications(0)
        val truth = installed.firstOrNull {
            val label = pm.getApplicationLabel(it).toString().lowercase(Locale.ROOT).replace(" ", "")
            label == "truthsocial" || it.packageName.contains("truthsocial",true)
        }
        val mode = InstrumentationRegistry.getArguments().getString("mode") ?: "primary"
        val targets = listOf(
            Target("Google", chrome, "https://www.google.com/search?q=Android+Developers&sb_test=" + System.currentTimeMillis()),
            Target("YouTube", "com.google.android.youtube", "https://www.youtube.com/watch?v=jNQXAC9IVRw"),
            Target("X", "com.twitter.android", "https://x.com/Google"),
            Target(if (truth == null) "Truth-web" else "Truth-app", truth?.packageName ?: chrome,
                if (truth == null) "https://truthsocial.com/" else null)
        )
        val known = listOf("google.com","googleapis.com","gstatic.com","googlevideo.com","youtube.com","youtu.be","ytimg.com","ggpht.com","googleusercontent.com","x.com","twitter.com","twimg.com","t.co","truthsocial.com","truthsocialcdn.com")
        fun service(domain: String) = known.firstOrNull { domain == it || domain.endsWith("."+it) }
        val hints = listOf("Android Developers", "developer.android.com", "Me at the zoo", "Google", "Follow", "Followers", "Log in", "Sign in","Try again","Tap to retry","Retry","Something went wrong","No internet","This site can’t be reached","This site can't be reached","ERR_", "You're offline","Check your connection","captcha","unusual traffic","Truth Social","Create an account","For you","关注","登录","重试","无法访问","没有网络","异常流量","验证您是真人","Reload","Couldn't","TWEETS", "Posts", "@Google", "Subscribe", "Pause", "正在播放", "Google LLC")
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var vm: BridgeViewModel
            scenario.onActivity { it.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON); vm = ViewModelProvider(it)[BridgeViewModel::class.java] }
            fun waitFor(label:String, check:()->Boolean) {
                val deadline=SystemClock.elapsedRealtime()+45000
                while (!check()) {
                    require(SystemClock.elapsedRealtime()<deadline) { label }
                    SystemClock.sleep(200)
                }
            }
            waitFor("Saved profile unavailable") { vm.screen.value.selected!=null && !vm.screen.value.busy }
            val expectedName = InstrumentationRegistry.getArguments().getString("expectedProfile")
            if (expectedName != null) require(vm.screen.value.selected?.name == expectedName)
            check(vm.screen.value.compiled != null) { "Selected profile is not ready" }
            require(VpnService.prepare(ctx)==null) { "User VPN consent required" }
            val profile=requireNotNull(vm.screen.value.profile)
            val overrides=requireNotNull(vm.screen.value.selected).overrides
            for(g in profile.groups.filter {it.name in listOf("main line","twitter","OpenAI")}) report("selected ${g.name}=${overrides.selections[g.name] ?: g.members.first()}")
            val labels=(profile.groups.map {it.name}+profile.proxies.map {it.name}+listOf("DIRECT","REJECT")).toSet()
            var temporaryId:String?=null
            val shortcut=InstrumentationRegistry.getArguments().getString("control")=="appOverride"
            if(shortcut) {
                val original=requireNotNull(vm.screen.value.selected)
                val packages=targets.associate { it.pkg to if(it.name=="X") "twitter" else "main line" }
                val copy=original.copy(id=java.util.UUID.randomUUID().toString(),name="Temporary comparison",
                    overrides=overrides.copy(apps=overrides.apps.filterNot {it.packageName in packages}+packages.map {AppOverride(it.key,it.value)}))
                ProfileStore(ctx).save(copy);temporaryId=copy.id
                runBlocking { vm.chooseProfile(copy.id).join() }
            }
            val started = CoreController.state.value.status != CoreController.Status.RUNNING
            try {
                if(started) runBlocking {vm.connect().join()}
                waitFor("VPN failed to start") { CoreController.state.value.status == CoreController.Status.RUNNING }
                for(t in targets.filter {mode=="all" || (mode=="primary" && !it.name.startsWith("Truth")) || mode.equals(it.name,true)}) {
                    report("begin ${t.name} package=${t.pkg} override=${vm.screen.value.selected?.overrides?.apps?.firstOrNull {it.packageName==t.pkg}?.policy ?: "profile"}")
                    val intent=if(t.url==null) pm.getLaunchIntentForPackage(t.pkg) else Intent(Intent.ACTION_VIEW, Uri.parse(t.url)).setPackage(t.pkg)
                    if(intent==null || intent.resolveActivity(pm)==null) {report("unavailable ${t.name}");continue}
                    val since=System.currentTimeMillis()
                    val old=CoreController.connections.value.associate {it.id to (it.upload+it.download)}
                    ctx.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    val seen=linkedMapOf<String,CoreController.ConnectionRecord>()
                    val marks=linkedSetOf<String>()
                    val samples=mutableListOf<String>()
                    repeat(12){i->
                        SystemClock.sleep(1400)
                        for(r in CoreController.connections.value) if((t.pkg in r.packages || (t.name.startsWith("Truth") && chrome in r.packages)) && (r.id !in old || old[r.id]!=r.upload+r.download)) seen[r.id]=r
                        if(i in listOf(4,11)) {
                            val buffer=ByteArrayOutputStream()
                            device.dumpWindowHierarchy(buffer)
                            val hierarchy=buffer.toString("UTF-8")
                            val strings=listOf(hierarchy)
                            if(hierarchy.contains("player") && hierarchy.contains("Pause",true)) marks.add("player pause control")
                            hints.filterTo(marks) {h-> strings.any {it.contains(h,true)} }
                            for(s in strings) Regex("ERR_[A-Z_]+").find(s)?.value?.let(marks::add)
                            if(t.name=="YouTube") {
                                val media=device.executeShellCommand("dumpsys media_session")
                                val playing=media.split("Session #").any { it.contains("com.google.android.youtube") && Regex("state=PlaybackState \\{state=PLAYING|state=PlaybackState \\{state=3|state=3,").containsMatchIn(it) }
                                samples.add("playback=$playing")
                            }
                        }
                    }
                    report("ui ${t.name} foreground=${device.currentPackageName} markers=${marks.joinToString("|")} ${samples.joinToString(",")}")
                    val routes=seen.values.groupBy {r->
                        val d=r.domain.ifBlank {r.destination.substringBeforeLast(':')}
                        val knownHost=service(d)
                        val host= if(knownHost!=null) d else if (d.any{it.isLetter()} && !d.contains(':')) "other-host" else "ip-only"
                        val group=(listOf(r.outbound)+r.chain).filter {it in labels}.distinct().joinToString(">")
                        listOf(host,r.network,group)
                    }
                    for((route,rs) in routes.entries.sortedByDescending{it.value.sumOf{r->r.download}}.take(35)) report("route ${t.name} ${route.joinToString(" ")} connections=${rs.size} rx=${rs.sumOf{it.download}} tx=${rs.sumOf{it.upload}}")
                    if (InstrumentationRegistry.getArguments().getString("inspectTraffic") == "true") {
                        val allowed = when (t.name) {
                            "Google" -> setOf("google.com")
                            "YouTube" -> setOf("youtube.com", "googlevideo.com", "googleapis.com")
                            "X" -> setOf("x.com", "twitter.com")
                            else -> emptySet()
                        }
                        val hit = seen.values.filter { service(it.host) in allowed && it.ruleLocation != null }
                            .maxByOrNull { it.download } ?: error("No attributed connection for ${t.name}")
                        report("inspector ${t.name} ${hit.host} rule=${hit.rule} line=${hit.ruleLocation?.line} route=${hit.routePath.joinToString(">")}")
                        device.executeShellCommand("am start -W -n dev.surgebridge.app/.MainActivity --activity-reorder-to-front")
                        val nav = device.wait(androidx.test.uiautomator.Until.findObject(By.text("流量")), 5000)
                        requireNotNull(nav).click()
                        val filter = requireNotNull(device.wait(androidx.test.uiautomator.Until.findObject(By.clazz("android.widget.EditText")), 5000))
                        filter.text = hit.host
                        requireNotNull(device.wait(androidx.test.uiautomator.Until.findObject(By.text(hit.host).clazz("android.widget.TextView")), 5000)).click()
                        requireNotNull(device.wait(androidx.test.uiautomator.Until.findObject(By.text("连接详情")), 5000))
                        device.pressBack()
                        device.findObject(By.text("清除"))?.click()
                        device.findObject(By.text("首页"))?.click()
                    }
                    val errs=CoreController.logs.value.filter{it.time>=since}.map{it.message.lowercase(Locale.ROOT)}
                    for(h in listOf("timeout","network unreachable","network is unreachable","connection refused","not supported","no route","tls handshake","dns: exchange failed")) {
                        val count=errs.count{h in it};if(count>0)report("window-error ${t.name} $h count=$count")
                    }
                }
            } finally { if(started) {vm.disconnect(); waitFor("VPN stop") {CoreController.state.value.status==CoreController.Status.STOPPED}}; temporaryId?.let { File(ctx.noBackupFilesDir,"profiles/$it.enc").delete() } }
        }
    }
}
