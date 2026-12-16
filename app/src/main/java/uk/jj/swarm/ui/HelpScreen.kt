package uk.jj.swarm.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.HelpOutline
import androidx.compose.material.icons.filled.AddLink
import androidx.compose.material.icons.filled.WorkspacePremium
import androidx.compose.material.icons.filled.BatteryChargingFull
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Hub
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Lightbulb
import androidx.compose.material.icons.filled.MoreHoriz
import androidx.compose.material.icons.filled.OndemandVideo
import androidx.compose.material.icons.filled.School
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.SettingsEthernet
import androidx.compose.material.icons.filled.Upload
import androidx.compose.material.icons.filled.Translate
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavHostController
import uk.jj.swarm.Ui

/** One piece of a help topic. */
sealed class HelpBit {
    data class P(val text: String) : HelpBit()                       // a paragraph
    data class H(val text: String) : HelpBit()                       // a small heading inside a topic
    data class Steps(val items: List<String>) : HelpBit()            // numbered steps
    data class Points(val items: List<Pair<String, String>>) : HelpBit()   // a word or name, then what it means
    data class Example(val label: String, val text: String) : HelpBit()    // something to type, shown in a box
    data class Tip(val text: String) : HelpBit()
    data class Go(val label: String, val route: String, val tab: Int = -1) : HelpBit()   // a button that opens the screen being described
}

data class HelpTopic(val id: String, val icon: ImageVector, val title: String, val summary: String, val bits: List<HelpBit>) {
    /** Everything in the topic as plain text, for the search box. */
    val text: String by lazy {
        (listOf(title, summary) + bits.flatMap { b ->
            when (b) {
                is HelpBit.P -> listOf(b.text); is HelpBit.H -> listOf(b.text); is HelpBit.Steps -> b.items
                is HelpBit.Points -> b.items.flatMap { listOf(it.first, it.second) }
                is HelpBit.Example -> listOf(b.label, b.text); is HelpBit.Tip -> listOf(b.text); is HelpBit.Go -> listOf(b.label)
            }
        }).joinToString(" ").lowercase()
    }
}

/** The whole of the in-app help. Written to be read by someone who has never used a torrent app. */
object Help {
    private fun p(t: String) = HelpBit.P(t)
    private fun h(t: String) = HelpBit.H(t)
    private fun steps(vararg s: String) = HelpBit.Steps(s.toList())
    private fun points(vararg s: Pair<String, String>) = HelpBit.Points(s.toList())
    private fun ex(label: String, t: String) = HelpBit.Example(label, t)
    private fun tip(t: String) = HelpBit.Tip(t)
    private fun go(label: String, route: String, tab: Int = -1) = HelpBit.Go(label, route, tab)

    val topics: List<HelpTopic> = listOf(
        HelpTopic("basics", Icons.Filled.School, "The basics, in two minutes", "What a torrent is, and the words you will see", listOf(
            p("A torrent is a way of downloading a file from lots of ordinary people at once, not from one website. Everyone who is downloading the file also passes on the bits they already have. The more people sharing, the faster it goes."),
            points(
                "Torrent" to "The file, or set of files, you are downloading. Also the small file (ending .torrent) that describes it.",
                "Magnet link" to "A link that starts with magnet: and points at a torrent. Tap one anywhere on your phone and Swarm TV offers to open it.",
                "Seeders (▲ green)" to "People who have the whole thing and are sharing it. This is the number that matters. No seeders usually means it will never finish.",
                "Leechers (▼ red)" to "People who are still downloading it, like you. They share the parts they have so far.",
                "Peers" to "Seeders and leechers together: everyone you are connected to for that torrent.",
                "Swarm TV" to "All the people sharing one torrent. It is where the app gets its name.",
                "Tracker" to "A server that keeps a list of who is sharing a torrent, so people can find each other.",
                "DHT" to "A way of finding other people without a tracker. See the topic called The DHT tab.",
                "Seeding" to "Carrying on sharing a torrent after your download has finished. It is how you give back.",
                "Ratio" to "How much you have uploaded compared with how much you downloaded. 1.0 means you gave back the same amount you took.",
            ),
            tip("Only download and share things you have the right to. Swarm TV cannot tell what is free to share and what is not. That part is up to you."),
        )),

        HelpTopic("add", Icons.Filled.AddLink, "Getting a torrent into Swarm TV", "Five ways to start a download", listOf(
            h("1. Search for it"),
            p("Go to the Search tab, type a few words and tap the magnifying glass. Tap the green arrow beside a result and it starts downloading."),
            go("Open the Search tab", "home", 1),
            h("2. Paste a link"),
            steps("Copy the magnet link (press and hold it, then Copy link).", "Open the Torrents tab and tap the link icon with a plus, at the top.", "Tap Paste from clipboard, then Add."),
            p("You can also paste the web address of a .torrent file, or a 40-character info-hash (the torrent's ID code)."),
            h("3. Tap a link in another app"),
            p("Tap a magnet link in your browser, in an email or in a message. Android asks which app to use. Choose Swarm TV. Opening a .torrent file from your Downloads works the same way."),
            h("4. Scan a QR code"),
            p("On the Torrents tab tap the link icon with a plus, then Scan QR, and point the camera at a magnet QR code. Someone else with Swarm TV can show you one: on their torrent's page, tap the three dots, then Show QR code."),
            h("5. Use Swarm TV's browser"),
            p("Open the side menu (the three lines, top left) and tap Browser. Go to any page that has torrents on it. When you tap a magnet link or a .torrent link, Swarm TV takes it."),
            go("Open the browser", "browser"),
        )),

        HelpTopic("torrents", Icons.Filled.CloudDownload, "The Torrents tab", "Watching, pausing, playing and deleting your downloads", listOf(
            p("This is your list. All shows everything, Downloading shows what is still coming, Complete shows what has finished."),
            points(
                "The round button on each row" to "Pauses or resumes that one torrent.",
                "Pause All / Resume All" to "Does the same for the whole list.",
                "The magnifying glass" to "Filters your own list by name. It does not search the internet. That is the Search tab.",
                "The tick-list icon" to "Lets you tick several torrents, then share or delete them together. Pressing and holding a row does the same.",
            ),
            h("What the words under a torrent mean"),
            points(
                "Finding details…" to "Swarm TV has the link and is asking other people for the file list. If it stays like this for a long time, nobody is sharing it right now.",
                "Queued" to "Waiting its turn. You set how many download at once in Settings, under Active Torrent Limit.",
                "Seeding" to "Finished, and now sharing with others.",
                "Complete" to "Finished, and no longer sharing.",
                "Paused" to "Stopped until you resume it.",
            ),
            h("Tap a torrent to open its page"),
            points(
                "Info" to "Progress, speed, how many people are connected, where it is saved.",
                "Files" to "Everything inside the torrent. Untick a file to skip it. Tap a finished file to open it. Press and hold to open it in another app.",
                "Peers" to "The people you are connected to right now.",
                "Trackers" to "The servers helping this torrent find people. You can add another one.",
                "Play now" to "Starts a video before it has finished. Swarm TV fetches the parts the player needs first: the start, a small index at the very end of the file, then on from wherever you are watching. Under the spinner it says what it is waiting for. A few seconds is normal, and so is a short wait each time you jump to a new place.",
                "The three dots" to "Copy the magnet link, show a QR code, set speed limits for this torrent only, move it up or down the queue, ask the trackers again, re-check the files, or delete.",
            ),
            h("Deleting"),
            p("When you delete, Swarm TV asks whether to delete the downloaded files too. Leave the box unticked to keep the files and just remove the torrent from the list."),
            p("With the files ticked, Swarm TV removes the files it tracks in their original location. Gallery exports are separate copies. File deletion may wait for an original drive to be reconnected."),
            p("When it has finished, Swarm TV tells you what it deleted. If a file couldn't be deleted (for example because its USB drive was disconnected), it names the file instead of saying it has gone."),
            p("Copies that a backup app such as Google Photos had already uploaded aren't on this phone, so delete those in that app. Files kept privately in Swarm TV are never backed up by those apps."),
            go("Open the Torrents tab", "home", 0),
        )),

        HelpTopic("search", Icons.Filled.Search, "The Search tab", "Finding torrents by keyword, and reading the results", listOf(
            steps("Type a few words in the box at the top.", "Tap the magnifying glass on the right.", "Wait a few seconds. Results appear as each source answers."),
            h("Reading a result"),
            points(
                "The coloured dot" to "Green means plenty of people are sharing it. Amber means only a few. Red means nobody is. Grey means Swarm TV could not find out.",
                "▲ and a number" to "Seeders. Higher is better and faster.",
                "▼ and a number" to "Leechers: people still downloading.",
                "Web seeded" to "The file is also kept on an ordinary web server, so it downloads even with no seeders. Internet Archive results are like this.",
                "The size and the age" to "How big the download is, and how long ago it was put up.",
                "The name underneath" to "Which source the result came from.",
            ),
            h("Narrowing it down"),
            points(
                "Filters, then All, Video, Audio and the rest" to "The type chips show only that kind of thing. Filters opens more: size, age, seeders, video quality and words to leave out. See the topic called Filters.",
                "The sort button (it says Seeders to start with)" to "Tap it to choose Most seeders, Newest first, Biggest first or Smallest first.",
                "The bell" to "Watches this search for you, with the filters you have on. See the topic called Feeds and the watchlist.",
                "EN under a title" to "An English translation of a Russian, Chinese or Japanese name. See the topic called Translating foreign titles.",
                "Risky or Check before downloading" to "The safety checks found something odd about the result. Tap it to see why. Swarm TV asks before downloading anything marked Risky.",
            ),
            h("Before you download"),
            p("Tap a result (not the arrow) to see more: the list of files inside it, where it came from, and any warning. Swarm TV warns you if a file looks like a program dressed up as a video, or if a video looks too small to be real."),
            h("Getting only some of the files"),
            p("On a result's page, tap Choose files above the file list. Untick the files you don't want, then tap Download. Only the ticked files are fetched. For example, one episode out of a whole series. You can still change this later from the torrent's own page on the Torrents tab."),
            tip("If nothing useful comes back, try fewer words, check which sources are switched on, or try the DHT tab."),
            go("Open the Search tab", "home", 1),
        )),

        HelpTopic("filters", Icons.Filled.Tune, "Filters", "Showing only the results you want, on the Search and DHT tabs", listOf(
            p("Both the Search tab and the DHT tab have the same filters, just under the search box. Each tab remembers its own, even after Swarm TV is closed."),
            h("The type chips"),
            points(
                "Video, Audio, Images, Books" to "Films and TV, music, pictures, and books, comics and documents.",
                "Software, Games" to "Programs and apps, and games of any kind.",
                "Archives" to "Zip, rar and similar packed files, where Swarm TV can't see what is inside.",
                "Other" to "Anything else.",
                "All" to "Everything, which is how it starts.",
            ),
            p("In the DHT tab the type comes from the files inside each torrent, so it is usually right. On the Search tab it comes from what the source says, or from the name when the source says nothing, so now and then a result lands in the wrong type."),
            h("The Filters button"),
            points(
                "Size" to "Slide the two ends to set the smallest and biggest you want.",
                "Age" to "Only results from the last day, week, month or year.",
                "Seeders" to "Only results with at least that many people sharing. Web-seeded results always count.",
                "Video quality" to "SD, 720p, 1080p or 4K, read from the name.",
                "Leave out" to "Words that hide a result if they are in its name, for example cam, sample or trailer.",
            ),
            p("The Filters button shows how many of these are on. Reset clears them all. If a source doesn't say something, such as a result's age, that result is hidden while that filter is on."),
            tip("Saving a search with the bell keeps the filters with it, so the watchlist only tells you about results that match."),
            go("Open the Search tab", "home", 1),
        )),

        HelpTopic("translate", Icons.Filled.Translate, "Translating foreign titles", "Russian, Chinese and Japanese names in English", listOf(
            p("Lots of torrents have Russian, Chinese or Japanese names. Swarm TV can put an English translation under each one, marked EN."),
            h("Switching it on"),
            steps(
                "Settings, then Translation.",
                "Turn on Show foreign titles in English.",
                "Tap Download beside each language you want. Russian is about 35 MB, Chinese and Japanese about 52 MB each. Each one downloads once.",
            ),
            h("What it does"),
            points(
                "Search tab" to "Foreign titles get their English line a moment after the results appear.",
                "DHT tab" to "Swarm TV works through your whole index in the background, then each new find as the crawler adds it. You can then type English words in the DHT tab's search box to find foreign entries.",
                "Your privacy" to "Translating happens on your phone with Mozilla's open-source Firefox translation engine. Titles are never sent anywhere. The language packs come from Mozilla and are checked before use.",
                "Battery" to "It works slowly in the background and waits while Battery Saver is on, unless the phone is charging.",
            ),
            tip("Machine translation of short torrent names is rough. It tells you what something is, but it won't be perfect English."),
            go("Open Settings", "settings"),
        )),

        HelpTopic("sources", Icons.Filled.Dns, "Search sources: where Search looks", "The built-in sources, what a source is, and the health dots", listOf(
            p("Swarm TV does not hold a list of torrents itself. When you search, it asks each of your sources and puts the answers together. A source is simply a website or service that lists torrents."),
            h("Built in"),
            points(
                "Internet Archive" to "A huge free library: old films, music, books and software that are in the public domain or freely licensed.",
                "Linux Tracker" to "Linux and other free, open-source system downloads.",
            ),
            p("Each has a switch, so you can turn it off."),
            h("The health dots"),
            p("Swarm TV tries every source with the word ubuntu once a day, and whenever you tap Check sources in Search sources. Each one gets a dot:"),
            points(
                "Green" to "Working: results came back.",
                "Amber" to "It answers but is slow, or gave nothing Swarm TV could read. It is still searched.",
                "Red" to "No answer. It is left out of searches until a later check finds it working, so a dead site never slows your searches down.",
            ),
            p("A source you add is checked straight away, so you can see at once whether it works."),
            p("Eight sources are checked at a time and each gets at most 40 seconds, so even a long list is done in a few minutes. The rest show Waiting until their turn. The check carries on if you leave the screen."),
            h("Adding your own"),
            p("There are two kinds you can add, and each has its own topic below:"),
            points(
                "A website" to "The easy one. You show Swarm TV the site's search results page and it reads that page for you.",
                "A Torznab or Jackett address" to "For people who run a program called Jackett or Prowlarr on a computer. More setting up, but it can search many sites at once.",
            ),
            tip("Any source you add is your choice. Many sites list things that are not free to share. Only download what you have the right to."),
            go("Open Search sources", "sources"),
        )),

        HelpTopic("website", Icons.Filled.Language, "How to add a website as a source", "Step by step, with an example", listOf(
            p("You are going to search the website once yourself, for the word test, and give Swarm TV the address of the page that comes up. Swarm TV then knows where the search word goes."),
            steps(
                "Open the website in your normal browser (Chrome, Samsung Internet).",
                "Use the website's own search box. Type the word test and search.",
                "You are now looking at the site's results page. Tap the address bar at the top and copy the whole address.",
                "Come back to Swarm TV. Open the side menu (three lines, top left) and tap Search sources.",
                "Tap + at the top, or Add a source.",
                "Tap Website.",
                "Paste the address into Results page address. Give it a name if you like.",
                "Tap Test. Swarm TV tries a search and tells you how many results it could read.",
                "Tap Save.",
            ),
            ex("What a results address looks like", "https://example.org/search?q=test"),
            p("Swarm TV swaps the word test for whatever you search for. In your list of sources you will see it written with {query} where test was. That is normal."),
            h("What Test can tell you"),
            points(
                "Working: 25 results came back" to "All good.",
                "…keeps its download links on each result's own page" to "Also good. The site's list has no download buttons, so when you tap Download, Swarm TV goes to that result's page and gets the link. If the page only shows its link after a tap, Swarm TV opens the page for you. Tap the site's own magnet or download link there and Swarm TV picks it up.",
                "It answered but gave no results Swarm TV could read" to "Check you copied the results page, not the home page, and that the address has the word test in it.",
                "Could not reach it" to "The site is down, or the address is wrong.",
            ),
            h("If a site still shows nothing"),
            steps(
                "Open the side menu and tap Browser.",
                "Go to the site there and let it load fully. Some sites first check that a real person is visiting.",
                "Go back and search again.",
            ),
            tip("Results from a website may show Seeders not known. That only means the site did not show the number in a way Swarm TV could read."),
            go("Open Search sources", "sources"),
        )),

        HelpTopic("torznab", Icons.Filled.SettingsEthernet, "Torznab and Jackett: what they are and how to set them up", "For searching many sites at once, using a computer at home", listOf(
            h("What they are"),
            points(
                "Jackett" to "A free program that runs on a computer (Windows, Mac or Linux), not on your phone. You tell it which torrent sites you use. It then searches all of them for you and hands back one tidy list.",
                "Prowlarr" to "Another free program that does the same job. Use either one.",
                "Torznab" to "The name of the language those programs speak. A Torznab address is just the web address Swarm TV uses to talk to Jackett or Prowlarr.",
                "API key" to "A long password made of letters and numbers. Jackett shows it to you. Swarm TV needs it to be allowed in.",
            ),
            p("You do not need any of this to use Swarm TV. It is an extra for people who want to search a lot of sites in one go. If that sounds like too much, add a website instead (see the topic above)."),
            h("Where to get Jackett"),
            steps(
                "On your computer, search the web for Jackett GitHub. The project lives at github.com/Jackett/Jackett.",
                "Open its Releases page and download the installer for your computer. On Windows it is the file ending Installer.Windows.exe.",
                "Install it and start it. It opens a page in your computer's browser, called the dashboard.",
            ),
            h("Setting Jackett up"),
            steps(
                "On the dashboard, click Add indexer. Indexer is Jackett's word for a torrent site.",
                "Pick the sites you want from the list and click the plus beside each.",
                "Each site you added now has a row with a button called Copy Torznab Feed. That is the address Swarm TV needs.",
                "The API key is in the top right corner of the dashboard.",
            ),
            h("Putting it into Swarm TV"),
            steps(
                "Find your computer's address on your Wi-Fi. On Windows: Settings, Network, Wi-Fi, your network, and look for IPv4 address. It looks like 192.168.1.50.",
                "In Swarm TV: side menu, Search sources, +, then Torznab / Jackett.",
                "In Torznab address, type the address from Copy Torznab Feed, but with your computer's address in place of 127.0.0.1 or localhost.",
                "In API key, type the key from the top right of the dashboard.",
                "Tap Test, then Save.",
            ),
            ex("One site through Jackett", "http://192.168.1.50:9117/api/v2.0/indexers/NAME-OF-SITE/results/torznab/"),
            ex("Every site you added to Jackett, in one go", "http://192.168.1.50:9117/api/v2.0/indexers/all/results/torznab/"),
            ex("One site through Prowlarr (the number is that site's number in Prowlarr)", "http://192.168.1.50:9696/1/api"),
            p("Change 192.168.1.50 to your own computer's address. In Prowlarr the API key is under Settings, then General."),
            h("Things that catch people out"),
            points(
                "127.0.0.1 or localhost does not work" to "Those mean this device. On your phone that is the phone, not the computer. Use the computer's Wi-Fi address.",
                "It only works at home" to "Yes. The phone has to be on the same Wi-Fi as the computer, and the computer has to be switched on with Jackett running.",
                "Could not reach it" to "Check the computer is on, Jackett is running, and Windows Firewall is not blocking it. In Jackett's settings, External access must be ticked.",
                "It answered but gave no results" to "The API key is probably wrong. Copy it again.",
            ),
            go("Open Search sources", "sources"),
        )),

        HelpTopic("dht", Icons.Filled.Hub, "The DHT tab", "What the DHT is, and how Swarm TV builds its own list from it", listOf(
            h("What the DHT is"),
            p("DHT stands for distributed hash table. Forget the name. Think of it as a giant phone book that no one company owns. Every torrent app in the world holds a few pages of it. When your app wants to find people sharing a torrent, it asks other apps, who pass it along until someone has the answer."),
            p("The DHT is how torrents keep working with no website and no tracker. But it has one big gap: you cannot search it by name. It only answers the question who is sharing torrent number such-and-such."),
            h("What Swarm TV does about that"),
            p("Swarm TV has a crawler. It quietly asks other apps on the DHT which torrents they know about. For each one it hears of, it asks the people sharing it for the name and the list of files. It writes those down in an index on your phone. Then you can search that index by name."),
            points(
                "It only fetches names and file lists" to "Nothing is downloaded until you tap the download arrow.",
                "The index is yours" to "It is stored on your phone and is not sent anywhere.",
                "It starts empty" to "It grows while Swarm TV is open, and overnight while the phone is charging on Wi-Fi. Expect hundreds to a few thousand an hour. Leave it charging for a night or two for a big index.",
                "Nobody has checked it" to "The DHT is everything everyone is sharing, good and bad. Titles that look adult are left out unless you change that. A torrent being in the index does not mean you have the right to download it.",
            ),
            h("Using the tab"),
            points(
                "The switch" to "Turns the crawler on or off.",
                "The line under the count" to "Crawling means it is working, and shows how many it has added. Waiting means your settings are holding it back, for example Wi-Fi only while you are on mobile data. The crawler slows right down while you are downloading, and pauses while a video plays, so it never gets in their way.",
                "The search box" to "Searches the index by name. Type words and tap the magnifying glass.",
                "Newest, Seeders, Biggest" to "Changes the order of the list.",
            ),
            h("Settings for it"),
            p("In Settings, under DHT index: choose when the crawler runs (off, charging and open, only while open, or always), set how many DHT nodes it works with, set the most torrents the index may hold, hide adult content, or clear the index and start again."),
            points(
                "DHT nodes" to "A slider from Light to Maximum. Nodes are the other apps on the DHT that the crawler asks. More nodes means it hears of more torrents, so the index grows faster. It also uses more data and battery. Normal is what Swarm TV has always used. Try More or Lots on Wi-Fi while charging.",
            ),
            tip("The count is not going up? Check Swarm TV is allowed to run in the background (Android Settings, Apps, Swarm TV, Battery, Unrestricted) and that you are on Wi-Fi."),
            go("Open the DHT tab", "home", 2),
        )),

        HelpTopic("media", Icons.Filled.OndemandVideo, "Video and Music tabs", "Playing what you have downloaded", listOf(
            p("The Video tab lists the videos you downloaded with Swarm TV. The Music tab lists the music on your phone, plus the audio you downloaded. Tap one to play it in Swarm TV's own player."),
            p("Videos still downloading are at the top of the Video tab, under Downloading now. Tap one to start watching straight away. You do not have to wait for it to finish."),
            h("Private, or in your gallery"),
            p("Downloads are private to start with. They are kept inside Swarm TV, where your gallery, music apps and other apps can't see them. The Video tab has two lists: In Swarm TV for private videos, and In Gallery for the ones you have added to your gallery."),
            points(
                "⋮ then Add to Gallery" to "Moves the video into Movies/Swarm TV, where your gallery shows it. The torrent carries on sharing it from there.",
                "⋮ then Make private" to "Takes it out of your gallery and back into Swarm TV.",
                "⋮ then Share" to "Sends it to another app without putting it in your gallery.",
                "⋮ then Delete" to "Deletes the selected copy. To remove an independent Gallery export, delete that copy separately. If this was the only wanted file, its torrent is removed as well.",
            ),
            p("Private downloads are deleted if you uninstall Swarm TV, so add anything you want to keep to your gallery first. To keep downloads in a public folder instead, turn off Keep downloads private in Settings."),
            points(
                "Video player" to "Tap the screen for the controls. It remembers where you stopped.",
                "Music player" to "Keeps playing when you leave Swarm TV or turn the screen off, with controls in the notification.",
                "Open in another app" to "On a torrent's Files tab, press and hold a file.",
            ),
            p("The first time, Swarm TV asks for permission to see the music on your phone. Without it the Music tab only shows what you downloaded."),
        )),

        HelpTopic("seeding", Icons.Filled.Upload, "Seeding: giving back", "What Swarm TV uploads, and how to control it", listOf(
            p("Torrents only work because people share. While you download, Swarm TV passes on the parts you already have. After a download finishes, it keeps sharing for a while. That is seeding."),
            p("Out of the box, Swarm TV seeds until it has given back the same amount it downloaded (a ratio of 1.0), and only on Wi-Fi. Then it stops by itself."),
            h("To change it"),
            p("Settings, under Seeding:"),
            points(
                "After a download finishes" to "Seed to ratio, stop straight away, or keep seeding until you pause it.",
                "Ratio to seed to" to "Half, the same amount, twice or three times what you downloaded.",
                "Stop seeding after" to "An optional time limit, from an hour to a week. Seeding stops when the time is up or the ratio is reached, whichever comes first. With Keep seeding, it stops when the time is up.",
                "Upload on Wi-Fi only" to "Leave this on unless you have unlimited mobile data.",
            ),
            go("Open Settings", "settings"),
        )),

        HelpTopic("privacy", Icons.Filled.Security, "Privacy and staying safe", "What other people can see, VPNs, and fake files", listOf(
            h("What others can see"),
            p("Everyone sharing a torrent can see the internet address (IP address) of everyone else sharing it. That is how torrents work in every app. It means your internet provider, and anyone watching that torrent, can tell that your connection took part."),
            h("VPN"),
            p("Swarm TV requires a VPN for internet activity. In Settings, open VPN. Use your existing Android VPN or import a WireGuard profile from a provider that allows P2P."),
            p("Keep the existing VPN active if it already protects Swarm TV. If it uses split tunnelling, add Swarm TV to its protected apps. Connecting built-in WireGuard can disconnect the existing VPN."),
            h("A VPN that doesn't hide you"),
            p("Ad blockers, firewalls and traffic monitors use the same VPN slot on Android, but traffic still leaves from your own address. When the network changes without a VPN, Swarm TV notes which internet provider it sees (one look-up at ipinfo.io), and when another app's VPN connects it looks once more through it. If nothing changed, that app doesn't count as protection, so torrent traffic stays paused and the VPN banner says why. The built-in WireGuard isn't checked this way."),
            h("Sources that start with http://"),
            p("An address that starts with http:// isn't encrypted, so your VPN company (or your internet provider, if the VPN drops) can read what you search for through it. Swarm TV warns when you add one, offers the https:// address if the site has it, and marks it in your list. Addresses on your home network, like a Jackett server on your computer, are fine."),
            h("If your VPN drops"),
            p("Active downloads and seeding pause. They resume when Swarm TV verifies a protected route again. The Transfers screen explains why traffic is paused."),
            h("Encryption"),
            p("This scrambles torrent traffic so simple network filters do not recognise it. It does not hide your address, and it is not a VPN. Prefer is the usual choice. Require is there if you want it: only peers that encrypt are used, which can mean fewer peers and slower downloads."),
            h("Fake and harmful files"),
            p("Files from torrents come from strangers. With Safety checks on, Swarm TV warns you about results that look fake and refuses to open program files (.exe, .apk and the like). A video is never a program. If a film turns out to be an .exe, delete it."),
            points(
                "Risky (red) in a list" to "Something is clearly wrong, for example a program inside what claims to be a film, or a file with a double ending like .mkv.exe. Swarm TV asks before downloading it.",
                "Check before downloading (amber)" to "Something is a bit odd, for example a 1080p film that is only a few megabytes. Tap the result to read why.",
            ),
            h("IP blocklist"),
            p("An optional list of addresses Swarm TV should refuse to connect to. If you have the web address of one, paste it under Settings, Privacy and safety, IP blocklist."),
            go("Open Settings", "settings"),
        )),

        HelpTopic("settings", Icons.Filled.Settings, "Settings explained", "Every setting, in plain words", listOf(
            h("Theme"),
            p("Light, Dark, or follow whatever your phone is set to."),
            h("Bandwidth"),
            points(
                "Wifi Networks Only" to "On: nothing downloads or uploads on mobile data. Turn it off only if you have plenty of data.",
                "Mobile data limit" to "Shows when Wifi Networks Only is off. Pick a monthly amount, from 500 MB to 20 GB. Swarm TV counts what it uses on mobile data and waits for Wi-Fi once it reaches the limit. The count starts again on the 1st of each month, or tap Reset this month's count. Off to start with.",
                "Download speed / Upload speed" to "Slide to set the fastest Swarm TV may go, from 50 KB/s up to 50 MB/s. Slide right to the end for No limit. Useful if Swarm TV makes everything else on your Wi-Fi slow.",
                "Active Torrent Limit" to "How many torrents download at the same time. The rest wait in a queue.",
                "Connection limit" to "The most people Swarm TV talks to at once. Lower it if your Wi-Fi struggles.",
            ),
            h("Storage"),
            points(
                "Download storage" to "Pick device storage or a removable drive. Existing transfers keep their original folder.",
                "Sort into folders" to "Puts downloads into Movies, TV, Music, Books, Pictures, Software, Games, Archives or Other, going by the files inside.",
                "Incoming Port" to "Leave at 0 unless you know you need a particular one.",
            ),
            h("Video"),
            points(
                "Play video while in background" to "Keeps the sound going when you leave the player.",
                "Resume music queue after video" to "Goes back to your music when a video ends.",
            ),
            h("Pro Setting"),
            points(
                "Auto-Shutdown" to "Closes Swarm TV when every download has finished.",
                "Battery Saver" to "Pauses everything when the battery drops below the level you pick, unless the phone is charging.",
                "Only while charging" to "Downloads wait until the phone is plugged in.",
                "Scheduled hours" to "Only download between two times, for example 1 in the morning to 7.",
            ),
            h("Downloads"),
            points(
                "Download in order" to "Downloads from start to finish so video can play sooner. A little slower overall.",
                "Add public trackers" to "Adds well-known open trackers to every torrent so it finds people faster. Leave on.",
                "Tracker list" to "The trackers used for that, one per line. Also used to look up seeders and leechers.",
            ),
            h("Translation"),
            p("Puts English under Russian, Chinese and Japanese titles. See the topic called Translating foreign titles."),
            h("Seeding, Privacy and safety, DHT index"),
            p("Each of these has its own topic in this help."),
            go("Open Settings", "settings"),
        )),

        HelpTopic("more", Icons.Filled.MoreHoriz, "Feeds, the watchlist and the other tools", "Everything else in the side menu", listOf(
            p("Open the side menu with the three lines at the top left."),
            h("Watchlist"),
            p("A saved search that Swarm TV runs for you about once an hour, across your search sources and your DHT index. When something new turns up, you get a notification. To add one, search for something on the Search tab or the DHT tab and tap the bell. The filters you have on are saved with it, and shown under its name."),
            h("RSS feeds"),
            p("An RSS feed is a list that a website keeps updated, like a news ticker of new torrents. Give Swarm TV the feed's address and it checks about once an hour."),
            points(
                "Filter" to "Words that must be in the title. Put a minus sign in front of a word to leave things out, for example ubuntu -beta.",
                "Download matches automatically" to "Starts the download by itself when something new matches.",
            ),
            h("Create a torrent"),
            p("Pick a file or folder you can share, then select Create and queue. Swarm TV keeps a private copy for seeding and produces a magnet link. Keep Swarm TV active and connected to a VPN to seed."),
            h("Browser"),
            p("A text-and-links browser for the TV remote. Magnet and .torrent links go to Transfers. The house icon saves the current address as the start page."),
            h("About and backup"),
            points(
                "Save a backup file" to "Puts your torrent list, sources, feeds, watchlist and settings into one file. Keep it private: it includes any API keys.",
                "Restore from a backup file" to "Brings them back, on this phone or a new one.",
                "Check for updates" to "Opens the Swarm TV page on torusapps.com.",
            ),
        )),

        HelpTopic("pro", Icons.Filled.WorkspacePremium, "Swarm TV extras", "App lock, VPN, storage and transfer statistics", listOf(
            p("Everything below is in Settings and starts switched off, apart from the storage guard. Turn on only what you want."),
            h("Privacy (Settings, Privacy and safety)"),
            points(
                "App lock" to "Asks for your PIN, or your fingerprint, to open Swarm TV after it has been out of sight for a few seconds. It also keeps Swarm TV out of the recent-apps preview. Downloads carry on while it's locked. If you forget the PIN, the only way back in is Android Settings, Apps, Swarm TV, Storage, Clear data, which removes your torrent list and settings too.",
                "Lock traffic to the VPN" to "Torrent traffic, and the seeder look-ups, only go through your VPN's own connection, so nothing can slip out on your normal one. With no VPN connected, nothing connects at all.",
                "SOCKS5 proxy" to "For VPN services that give you a proxy address, port, username and password rather than an app.",
            ),
            h("Downloading"),
            points(
                "Second speed limits" to "Settings, Bandwidth. A second, slower set of limits, used between set hours or when you tap the speed button at the top of the Torrents tab.",
                "Storage guard" to "Settings, Bandwidth. Pauses downloads when the selected storage is nearly full (1 GB to start with), and carries on when space is freed.",
                "Duplicate warning" to "If you add a torrent you've downloaded before, Swarm TV tells you when, and if it's already in your list it says so instead of adding it twice.",
                "Watch folder" to "Settings, Downloads. Save a .torrent file into the folder (Download/Torrents to start with) and, while Swarm TV is running, it's added within half a minute and the file is renamed to end in .added. It needs file access.",
                "Reorder the queue" to "On the Downloading tab, drag the handle on the left of a torrent up or down. The one at the top downloads first.",
                "Remove when finished seeding" to "Settings, Seeding. Takes finished torrents off your list once they've done seeding. The files stay.",
            ),
            h("Watching and listening"),
            points(
                "Album covers" to "The Music tab shows the picture inside each song, or a cover.jpg or folder.jpg in its folder.",
                "Stats" to "In the side menu. How much you've downloaded and uploaded, your ratio, and a chart of the last 12 months. Counted on the phone only.",
            ),
            go("Open Settings", "settings"),
        )),

        HelpTopic("fix", Icons.Filled.Build, "When something is not working", "The usual causes, and what to do", listOf(
            h("A torrent sits at 0%, or says Finding details…"),
            points(
                "Nobody is sharing it" to "Look at the seeders. If it is 0 or not known, it may never start. Try a different result.",
                "You are on mobile data" to "Wifi Networks Only is on to protect your data. Connect to Wi-Fi.",
                "VPN required" to "Open Settings and connect a VPN that covers Swarm TV. Downloads remain paused until a protected route is available.",
                "Scheduled hours or Only while charging is on" to "It is waiting for the right time, or for the charger.",
            ),
            h("It is slow"),
            p("Speed depends on how many seeders there are and how fast they are, not on Swarm TV. Check Download speed in Settings is set to No limit (slid right to the end). On the torrent's page, tap the three dots, then Ask trackers again."),
            h("Downloads stop when the screen is off"),
            p("Android is putting Swarm TV to sleep. Open Android Settings, Apps, Swarm TV, Battery, and choose Unrestricted."),
            h("I cannot find my files"),
            p("Downloads are stored in the app’s folders on the device or USB drive you selected. Use Library to play them and Share to export an individual file."),
            h("Search shows nothing"),
            p("Check at least one source is switched on, under Search sources. Try fewer words. The built-in sources only hold free material, so a search for a new film will find nothing there."),
            h("A website source shows nothing"),
            p("See the end of the topic called How to add a website as a source."),
            h("The DHT index is not growing"),
            p("See the tip at the end of the topic called The DHT tab."),
            h("Swarm TV will not open a file"),
            p("If it is a program file (.exe, .apk and similar), that is on purpose. For anything else, press and hold the file to open it in another app."),
        )),
    )
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun HelpScreen(nav: NavHostController) {
    var query by remember { mutableStateOf("") }
    var open by remember { mutableStateOf((Ui.helpTopic ?: "").also { Ui.helpTopic = null }) }
    val words = query.trim().lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
    val shown = if (words.isEmpty()) Help.topics else Help.topics.filter { t -> words.all { t.text.contains(it) } }

    BackPage("Help", { nav.popBackStack() }) {
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(bottom = 28.dp)) {
            Text("How to use Swarm TV. Tap a heading to open it.", fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(start = 22.dp, end = 22.dp, top = 14.dp))
            OutlinedTextField(query, { query = it }, singleLine = true, shape = RoundedCornerShape(22.dp), placeholder = { Text("Search the help") },
                leadingIcon = { Icon(Icons.Filled.Search, null) }, keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search), keyboardActions = KeyboardActions(onSearch = {}),
                modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp))
            if (shown.isEmpty()) Text("Nothing in the help matches those words. Try one word, such as seeders or Jackett.", fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 22.dp, vertical = 12.dp))
            for (t in shown) androidx.compose.runtime.key(t.id) {
                val isOpen = open == t.id || (words.isNotEmpty() && shown.size == 1)
                // Opening a topic low down the list would leave its text off the bottom of the screen, so bring it up.
                val req = remember { androidx.compose.foundation.relocation.BringIntoViewRequester() }
                androidx.compose.runtime.LaunchedEffect(isOpen) { if (isOpen) { kotlinx.coroutines.delay(320); try { req.bringIntoView() } catch (e: Exception) { } } }
                Surface(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 5.dp).then(Modifier.bringIntoViewRequesterCompat(req)), shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
                    Column {
                        Row(Modifier.fillMaxWidth().tvFocus().clickable { open = if (open == t.id) "" else t.id }.padding(start = 16.dp, end = 12.dp, top = 14.dp, bottom = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(t.icon, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(26.dp))
                            Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
                                Text(t.title, fontSize = 16.sp, fontWeight = FontWeight.Bold, lineHeight = 20.sp)
                                Text(t.summary, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, lineHeight = 17.sp)
                            }
                            Icon(if (isOpen) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore, if (isOpen) "Close" else "Open")
                        }
                        AnimatedVisibility(isOpen) { Column(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp)) { t.bits.forEach { HelpBitView(it, nav) } } }
                    }
                }
            }
        }
    }
}

@Composable
private fun HelpBitView(b: HelpBit, nav: NavHostController) {
    val body = MaterialTheme.colorScheme.onSurface
    val soft = MaterialTheme.colorScheme.onSurfaceVariant
    when (b) {
        is HelpBit.P -> Text(b.text, fontSize = 15.sp, lineHeight = 22.sp, color = body, modifier = Modifier.padding(top = 8.dp))
        is HelpBit.H -> Text(b.text, fontSize = 15.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(top = 18.dp))
        is HelpBit.Steps -> Column(Modifier.padding(top = 6.dp)) {
            b.items.forEachIndexed { i, s ->
                Row(Modifier.padding(top = 8.dp)) {
                    Box(Modifier.size(24.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primary), contentAlignment = Alignment.Center) { Text("${i + 1}", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onPrimary) }
                    Text(s, fontSize = 15.sp, lineHeight = 22.sp, color = body, modifier = Modifier.padding(start = 12.dp).weight(1f))
                }
            }
        }
        is HelpBit.Points -> Column(Modifier.padding(top = 4.dp)) {
            b.items.forEach { (k, v) ->
                Column(Modifier.padding(top = 10.dp)) {
                    Text(k, fontSize = 15.sp, fontWeight = FontWeight.Medium, color = body, lineHeight = 20.sp)
                    Text(v, fontSize = 14.sp, lineHeight = 20.sp, color = soft)
                }
            }
        }
        is HelpBit.Example -> Column(Modifier.padding(top = 12.dp)) {
            Text(b.label, fontSize = 13.sp, color = soft)
            Surface(Modifier.fillMaxWidth().padding(top = 4.dp), shape = RoundedCornerShape(10.dp), color = MaterialTheme.colorScheme.surface) {
                SelectionContainer { Text(b.text, fontSize = 13.sp, fontFamily = FontFamily.Monospace, lineHeight = 19.sp, color = body, modifier = Modifier.padding(12.dp)) }
            }
        }
        is HelpBit.Tip -> Surface(Modifier.fillMaxWidth().padding(top = 14.dp), shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.tertiaryContainer) {
            Row(Modifier.padding(12.dp)) {
                Icon(Icons.Filled.Lightbulb, null, tint = MaterialTheme.colorScheme.onTertiaryContainer, modifier = Modifier.size(20.dp))
                Text(b.text, fontSize = 14.sp, lineHeight = 20.sp, color = MaterialTheme.colorScheme.onTertiaryContainer, modifier = Modifier.padding(start = 10.dp))
            }
        }
        is HelpBit.Go -> OutlinedButton(onClick = {
            if (b.route == "home") { Ui.tab.value = b.tab; nav.popBackStack("home", false) } else nav.navigate(b.route)
        }, shape = RoundedCornerShape(24.dp), modifier = Modifier.padding(top = 16.dp)) { Text(b.label) }
    }
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
private fun Modifier.bringIntoViewRequesterCompat(r: androidx.compose.foundation.relocation.BringIntoViewRequester): Modifier = this.then(Modifier.bringIntoViewRequester(r))

/** The row that opens the help, used at the top of Settings and on the screens the help explains. */
@Composable
fun HelpLink(nav: NavHostController, label: String, sub: String, topic: String? = null) {
    Surface(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp), shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.primaryContainer) {
        Row(Modifier.fillMaxWidth().tvFocus().clickable { Ui.helpTopic = topic; nav.navigate("help") }.padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.AutoMirrored.Filled.HelpOutline, null, tint = MaterialTheme.colorScheme.onPrimaryContainer, modifier = Modifier.size(26.dp))
            Column(Modifier.weight(1f).padding(start = 14.dp)) {
                Text(label, fontSize = 16.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onPrimaryContainer)
                Text(sub, fontSize = 13.sp, color = MaterialTheme.colorScheme.onPrimaryContainer, lineHeight = 17.sp)
            }
            Spacer(Modifier.width(6.dp))
        }
    }
}
