package com.mycameras.app

import android.content.Context
import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.pm.ServiceInfo
import android.os.IBinder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import android.content.pm.PackageManager
import android.os.Build
import android.graphics.Bitmap
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.view.PixelCopy
import android.view.SurfaceView
import android.widget.Toast
import android.content.Intent
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.platform.LocalContext
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.rtsp.RtspMediaSource
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.common.MimeTypes
import androidx.media3.ui.PlayerView
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import org.json.JSONArray
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.util.UUID
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import android.util.Base64
import androidx.documentfile.provider.DocumentFile
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import java.io.File


private fun buildCameraMediaSource(context:Context, rawUrl:String, username:String, password:String):MediaSource? {
 val raw=rawUrl.trim()
 if(raw.isBlank()) return null
 val uri=if(username.isNotBlank()&&!raw.contains("@")&&raw.startsWith("rtsp://")) {
  val rest=raw.removePrefix("rtsp://")
  Uri.parse("rtsp://${Uri.encode(username)}:${Uri.encode(password)}@${rest}")
 } else Uri.parse(raw)
 return when {
  raw.startsWith("rtsp://",true) -> RtspMediaSource.Factory().setForceUseRtpTcp(true).createMediaSource(MediaItem.fromUri(uri))
  raw.startsWith("http://",true)||raw.startsWith("https://",true) -> {
   val request=DefaultHttpDataSource.Factory().setAllowCrossProtocolRedirects(true)
   if(username.isNotBlank()) request.setDefaultRequestProperties(mapOf("Authorization" to "Basic " + android.util.Base64.encodeToString("$username:$password".toByteArray(),android.util.Base64.NO_WRAP)))
   val item=when {
    raw.substringBefore("?").endsWith(".m3u8",true) -> MediaItem.Builder().setUri(uri).setMimeType(MimeTypes.APPLICATION_M3U8).build()
    raw.substringBefore("?").endsWith(".mpd",true) -> MediaItem.Builder().setUri(uri).setMimeType(MimeTypes.APPLICATION_MPD).build()
    else -> MediaItem.fromUri(uri)
   }
   androidx.media3.exoplayer.source.DefaultMediaSourceFactory(context).setDataSourceFactory(request).createMediaSource(item)
  }
  else -> null
 }
}

private data class CameraEntry(
 val id:String=UUID.randomUUID().toString(), val name:String, val host:String, val port:String,
 val protocol:String, val address:String="", val streamUrl:String="", val username:String="", val password:String=""
)
class MainActivity:ComponentActivity(){
 override fun onCreate(savedInstanceState:Bundle?){super.onCreate(savedInstanceState);setContent{MyCamerasApp(this)}}
}
private fun pinHash(pin:String,salt:ByteArray):String {
 val spec=PBEKeySpec(pin.toCharArray(),salt,120000,256)
 val bytes=SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
 spec.clearPassword()
 return Base64.encodeToString(bytes,Base64.NO_WRAP)
}

private fun verifyPin(pin: String, saltBase64: String?, expectedHash: String?): Boolean {
    if (saltBase64.isNullOrBlank() || expectedHash.isNullOrBlank()) return false
    return runCatching {
        val salt = Base64.decode(saltBase64, Base64.NO_WRAP)
        val actual = Base64.decode(pinHash(pin, salt), Base64.NO_WRAP)
        val expected = Base64.decode(expectedHash, Base64.NO_WRAP)
        java.security.MessageDigest.isEqual(actual, expected)
    }.getOrDefault(false)
}

private fun securePrefs(context:Context)=try {
 val key=MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build()
 EncryptedSharedPreferences.create(context,"my_cameras_secure",key,EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM)
} catch(_:Exception) { context.getSharedPreferences("my_cameras_secure_fallback",Context.MODE_PRIVATE) }

@OptIn(ExperimentalMaterial3Api::class)
@Composable private fun MyCamerasApp(context:Context){
 val prefs= remember{securePrefs(context)}
 var dark by remember{mutableStateOf(prefs.getBoolean("dark",true))}
 var tab by remember{mutableIntStateOf(0)}
 var showAdd by remember{mutableStateOf(false)}
 var editing by remember{mutableStateOf<CameraEntry?>(null)}
 var cameras by remember{mutableStateOf(loadCameras(prefs.getString("cameras","[]")?:"[]"))}
 var selected by remember{mutableStateOf<CameraEntry?>(null)}
 var multiView by remember{mutableStateOf(false)}
 var discovered by remember{mutableStateOf<List<CameraEntry>>(emptyList())}
 var scanning by remember{mutableStateOf(false)}
 var message by remember{mutableStateOf("Πρόσθεσε κάμερα με RTSP ή αναζήτησε συσκευές ONVIF στο Wi-Fi.")}
 var backupMessage by remember{mutableStateOf("")}
 var motionEvents by remember { mutableStateOf(loadMotionEvents(context)) }
 var snapshotFolder by remember{mutableStateOf(prefs.getString("snapshot_folder",null))}
 var retentionDays by remember{mutableIntStateOf(prefs.getInt("recording_retention_days",0))}
 var maxStorageGb by remember{mutableIntStateOf(prefs.getInt("recording_max_storage_gb",0))}
 var showQuotaDialog by remember{mutableStateOf(false)}
 var showRetentionDialog by remember{mutableStateOf(false)}
 var storageSummary by remember{mutableStateOf("Υπολογισμός χώρου εγγραφών…")}
 var refreshingStorage by remember{mutableStateOf(false)}
 val chooseSnapshotFolder=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()){uri->if(uri!=null){runCatching{context.contentResolver.takePersistableUriPermission(uri,Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION);snapshotFolder=uri.toString();prefs.edit().putString("snapshot_folder",snapshotFolder).apply();backupMessage="Ο φάκελος στιγμιότυπων αποθηκεύτηκε."}.onFailure{backupMessage="Αποτυχία επιλογής φακέλου: ${it.message}"}}}
 var pinSetup by remember{mutableStateOf(false)}
 var pinEntry by remember{mutableStateOf("")}
 var pinError by remember{mutableStateOf("")}
 var unlocked by remember{mutableStateOf(prefs.getString("pin_hash",null)==null)}
 var newPin by remember{mutableStateOf("")}
 var confirmPin by remember{mutableStateOf("")}
 val exportBackup=rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")){uri->if(uri!=null){runCatching{context.contentResolver.openOutputStream(uri)?.use{out->out.write(JSONObject().put("format","my-cameras-backup-v1").put("cameras",JSONArray(prefs.getString("cameras","[]")?:"[]")).put("dark",dark).put("recordingRetentionDays",retentionDays).put("recordingMaxStorageGb",maxStorageGb).toString(2).toByteArray(Charsets.UTF_8))};backupMessage="Το αντίγραφο ασφαλείας αποθηκεύτηκε."}.onFailure{backupMessage="Αποτυχία αποθήκευσης: ${it.message}"}}}
 val importBackup=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()){uri->if(uri!=null){runCatching{val raw=context.contentResolver.openInputStream(uri)!!.bufferedReader().use{it.readText()};val obj=JSONObject(raw);require(obj.optString("format")=="my-cameras-backup-v1"){"Μη έγκυρο αρχείο MY CAMERAS"};val array=obj.getJSONArray("cameras");val restored=loadCameras(array.toString());prefs.edit().putString("cameras",saveCameras(restored)).putBoolean("dark",obj.optBoolean("dark",true)).apply();cameras=restored;dark=obj.optBoolean("dark",true);retentionDays=obj.optInt("recordingRetentionDays",0).coerceIn(0,60);maxStorageGb=obj.optInt("recordingMaxStorageGb",0).coerceIn(0,500);prefs.edit().putInt("recording_retention_days",retentionDays).putInt("recording_max_storage_gb",maxStorageGb).apply();backupMessage="Η επαναφορά ολοκληρώθηκε. Κάμερες: ${restored.size}"}.onFailure{backupMessage="Αποτυχία επαναφοράς: ${it.message}"}}}
 val scope= rememberCoroutineScope()
 LaunchedEffect(retentionDays) {
  storageSummary = withContext(Dispatchers.IO) { cleanupOldRecordings(context, retentionDays, maxStorageGb) }
 }
 LaunchedEffect(tab) {
  if (tab == 1) {
   refreshingStorage = true
   try {
    storageSummary = withContext(Dispatchers.IO) { cleanupOldRecordings(context, retentionDays, maxStorageGb) }
   } finally {
    refreshingStorage = false
   }
  }
 }
 MaterialTheme(colorScheme=if(dark) darkColorScheme() else lightColorScheme()){
  Scaffold(topBar={TopAppBar(title={Column{Text("MY CAMERAS",fontWeight=FontWeight.Bold);Text("Κέντρο παρακολούθησης",style=MaterialTheme.typography.labelSmall)}},navigationIcon={if(selected!=null||multiView)IconButton(onClick={selected=null;multiView=false}){Icon(Icons.Default.ArrowBack,"Πίσω")}},actions={IconButton(onClick={tab=1;selected=null}){Icon(Icons.Default.Settings,"Ρυθμίσεις")}})},
   bottomBar={NavigationBar{NavigationBarItem(tab==0,{tab=0;selected=null},{Icon(Icons.Default.Videocam,null)},label={Text("Κάμερες")});NavigationBarItem(tab==1,{tab=1;selected=null},{Icon(Icons.Default.Settings,null)},label={Text("Ρυθμίσεις")})}},
   floatingActionButton={if(tab==0&&selected==null)FloatingActionButton(onClick={showAdd=true}){Icon(Icons.Default.Add,"Προσθήκη")}}){pad->
   when {
    tab==1 -> Column(Modifier.padding(pad).fillMaxSize().padding(16.dp),verticalArrangement=Arrangement.spacedBy(14.dp)){
      Text("Ρυθμίσεις",style=MaterialTheme.typography.headlineSmall,fontWeight=FontWeight.Bold)
      Card { Row(Modifier.fillMaxWidth().padding(16.dp),verticalAlignment=Alignment.CenterVertically){Column(Modifier.weight(1f)){Text("Σκούρο θέμα");Text("Αλλαγή εμφάνισης",style=MaterialTheme.typography.bodySmall)};Switch(dark,{dark=it;prefs.edit().putBoolean("dark",it).apply()})} }
      Text("Ασφάλεια εφαρμογής",style=MaterialTheme.typography.titleMedium,fontWeight=FontWeight.SemiBold)
      OutlinedButton(onClick={pinSetup=true;newPin="";confirmPin="";pinError=""},modifier=Modifier.fillMaxWidth()){Icon(Icons.Default.Lock,null);Spacer(Modifier.width(8.dp));Text(if(prefs.getString("pin_hash",null)==null)"Ορισμός PIN" else "Αλλαγή PIN")}
      if(prefs.getString("pin_hash",null)!=null) TextButton(onClick={prefs.edit().remove("pin_hash").remove("pin_salt").apply();unlocked=true}){Text("Απενεργοποίηση PIN")}
      Text("Το PIN προστατεύει το άνοιγμα της εφαρμογής σε αυτή τη συσκευή.",style=MaterialTheme.typography.bodySmall) 
      Text("Αποθήκευση αρχείων",style=MaterialTheme.typography.titleMedium,fontWeight=FontWeight.SemiBold)
      Text(if(snapshotFolder==null)"Στιγμιότυπα και εγγραφές αποθηκεύονται αρχικά στον χώρο της εφαρμογής. Επίλεξε φάκελο για εξαγωγή στην SD." else "Οι εγγραφές και τα στιγμιότυπα αντιγράφονται στον επιλεγμένο φάκελο μετά την αποθήκευση.",style=MaterialTheme.typography.bodySmall)
      OutlinedButton(onClick={chooseSnapshotFolder.launch(null)},modifier=Modifier.fillMaxWidth()){Icon(Icons.Default.Folder,null);Spacer(Modifier.width(8.dp));Text("Επιλογή φακέλου αποθήκευσης / κάρτας SD")}
      if(snapshotFolder!=null)TextButton(onClick={snapshotFolder=null;prefs.edit().remove("snapshot_folder").apply()}){Text("Χρήση ξανά της εσωτερικής μνήμης")}
      Text("Διαχείριση χώρου εγγραφών",style=MaterialTheme.typography.titleMedium,fontWeight=FontWeight.SemiBold)
      Text(storageSummary,style=MaterialTheme.typography.bodySmall)
      OutlinedButton(onClick={
       refreshingStorage=true
       scope.launch {
        storageSummary=withContext(Dispatchers.IO){cleanupOldRecordings(context,retentionDays,maxStorageGb)}
        refreshingStorage=false
       }
      },enabled=!refreshingStorage,modifier=Modifier.fillMaxWidth()) {
       if(refreshingStorage) CircularProgressIndicator(Modifier.size(18.dp),strokeWidth=2.dp) else Icon(Icons.Default.Refresh,null)
       Spacer(Modifier.width(8.dp));Text(if(refreshingStorage)"Ανανέωση…" else "Ανανέωση στοιχείων χώρου")
      }
      OutlinedButton(onClick={showQuotaDialog=true},modifier=Modifier.fillMaxWidth()) {
       Icon(Icons.Default.Storage,null);Spacer(Modifier.width(8.dp))
       Text(if(maxStorageGb==0)"Όριο χώρου: Χωρίς όριο" else "Όριο χώρου εγγραφών: $maxStorageGb GB")
      }
      OutlinedButton(onClick={showRetentionDialog=true},modifier=Modifier.fillMaxWidth()) {
       Icon(Icons.Default.AutoDelete,null);Spacer(Modifier.width(8.dp))
       Text(if(retentionDays==0)"Αυτόματη διαγραφή: Ποτέ" else "Αυτόματη διαγραφή μετά από $retentionDays ημέρες")
      }
      Text("Η εκκαθάριση αφαιρεί μόνο παλιά αρχεία εγγραφών βίντεο από τον εσωτερικό χώρο της εφαρμογής. Δεν διαγράφει στιγμιότυπα ή αρχεία στον φάκελο SD.",style=MaterialTheme.typography.bodySmall)
      Text("Αντίγραφο ασφαλείας",style=MaterialTheme.typography.titleMedium,fontWeight=FontWeight.SemiBold)
      Text("Το αντίγραφο περιλαμβάνει τις διευθύνσεις και τα στοιχεία σύνδεσης των καμερών. Το αρχείο JSON δεν είναι κρυπτογραφημένο· φύλαξέ το σε ασφαλές σημείο και μην το στείλεις σε άλλους.",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.error)
      OutlinedButton(onClick={exportBackup.launch("MY-CAMERAS-backup.json")},modifier=Modifier.fillMaxWidth()){Icon(Icons.Default.Save,null);Spacer(Modifier.width(8.dp));Text("Δημιουργία αντιγράφου ασφαλείας")}
      OutlinedButton(onClick={importBackup.launch(arrayOf("application/json"))},modifier=Modifier.fillMaxWidth()){Icon(Icons.Default.Restore,null);Spacer(Modifier.width(8.dp));Text("Επαναφορά αντιγράφου")}
      if(backupMessage.isNotBlank())Text(backupMessage,style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.secondary)
      Text("Ασφάλεια: τα στοιχεία σύνδεσης αποθηκεύονται τοπικά σε κρυπτογραφημένες προτιμήσεις Android (με εφεδρική αποθήκευση αν η συσκευή δεν υποστηρίζει την κρυπτογράφηση).",style=MaterialTheme.typography.bodyMedium)
      Text("Η πρόσβαση εκτός σπιτιού, ειδοποιήσεις κίνησης και PTZ απαιτούν έλεγχο συμβατότητας ανά μοντέλο κάμερας.",style=MaterialTheme.typography.bodySmall)
      Text("Ιστορικό ανίχνευσης κίνησης",style=MaterialTheme.typography.titleMedium,fontWeight=FontWeight.SemiBold)
      Text("Αποθηκεύονται τοπικά έως 200 πρόσφατα συμβάντα ONVIF.",style=MaterialTheme.typography.bodySmall)
      if (motionEvents.isEmpty()) {
       Text("Δεν υπάρχουν καταγεγραμμένα συμβάντα.",style=MaterialTheme.typography.bodySmall)
      } else {
       motionEvents.take(20).forEach { event ->
        ListItem(
         headlineContent = { Text(event.optString("cameraName", "Κάμερα")) },
         supportingContent = { Text(java.util.Date(event.optLong("timestamp")).toString()) },
         leadingContent = { Icon(Icons.Default.NotificationsActive, null) }
        )
       }
      }
      Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
       OutlinedButton(onClick={motionEvents=loadMotionEvents(context)}) { Text("Ανανέωση") }
       TextButton(onClick={
        context.getSharedPreferences("my_cameras_motion_history",Context.MODE_PRIVATE).edit().remove("events").apply()
        motionEvents=emptyList()
       },enabled=motionEvents.isNotEmpty()) { Text("Καθαρισμός ιστορικού") }
      }
      Text("MY CAMERAS · 0.6.8",style=MaterialTheme.typography.labelSmall)
    }
    multiView -> MultiCameraScreen(cameras)
    selected!=null -> LiveCameraScreen(selected!!, snapshotFolder, retentionDays, maxStorageGb)
    else -> Column(Modifier.padding(pad).fillMaxSize().padding(16.dp)){
      Text("Οι κάμερές μου",style=MaterialTheme.typography.headlineSmall,fontWeight=FontWeight.Bold)
      Text("RTSP · HTTP/HTTPS · HLS · DASH · ONVIF discovery",style=MaterialTheme.typography.bodyMedium)
      if(cameras.size>=2){ Spacer(Modifier.height(8.dp)); OutlinedButton(onClick={multiView=true},modifier=Modifier.fillMaxWidth()){Icon(Icons.Default.GridView,null);Spacer(Modifier.width(8.dp));Text("Προβολή έως 4 καμερών μαζί")} }
      Spacer(Modifier.height(10.dp))
      Button(onClick={scanning=true;message="Αναζήτηση ONVIF στο τοπικό Wi-Fi…";scope.launch{val r=withContext(Dispatchers.IO){discoverOnvif(context)};discovered=r;scanning=false;message=if(r.isEmpty())"Δεν βρέθηκαν ONVIF συσκευές. Μπορείς να προσθέσεις κάμερα χειροκίνητα." else "Βρέθηκαν ${r.size} συσκευές."}},enabled=!scanning,modifier=Modifier.fillMaxWidth()){
       if(scanning)CircularProgressIndicator(Modifier.size(18.dp),strokeWidth=2.dp) else Icon(Icons.Default.Search,null);Spacer(Modifier.width(8.dp));Text(if(scanning)"Αναζήτηση…" else "Αναζήτηση καμερών στο Wi-Fi")
      }
      Text(message,style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.secondary,modifier=Modifier.padding(vertical=8.dp))
      discovered.forEach{d->Card(Modifier.fillMaxWidth().padding(vertical=3.dp)){Row(Modifier.padding(10.dp),verticalAlignment=Alignment.CenterVertically){Icon(Icons.Default.CameraAlt,null);Column(Modifier.weight(1f).padding(horizontal=8.dp)){Text(d.name,fontWeight=FontWeight.SemiBold);Text(d.host,style=MaterialTheme.typography.bodySmall)};TextButton(onClick={if(cameras.none{it.host==d.host}){cameras=cameras+d.copy(streamUrl="");prefs.edit().putString("cameras",saveCameras(cameras)).apply()}}){Text("Προσθήκη")}}}}
      Spacer(Modifier.height(8.dp))
      if(cameras.isEmpty()) Card(Modifier.fillMaxWidth(),shape=RoundedCornerShape(18.dp)){Column(Modifier.padding(20.dp),horizontalAlignment=Alignment.CenterHorizontally){Icon(Icons.Default.Videocam,null,Modifier.size(40.dp));Text("Δεν έχεις προσθέσει κάμερες",fontWeight=FontWeight.SemiBold);Text("Πάτησε + για να καταχωρίσεις τη διεύθυνση RTSP.",style=MaterialTheme.typography.bodySmall)}}
      else LazyColumn(verticalArrangement=Arrangement.spacedBy(8.dp)){items(cameras,key={it.id}){c->Card(Modifier.fillMaxWidth()){Row(Modifier.padding(12.dp),verticalAlignment=Alignment.CenterVertically){Icon(Icons.Default.Videocam,null);Column(Modifier.weight(1f).padding(horizontal=10.dp)){Text(c.name,fontWeight=FontWeight.SemiBold);Text("${c.host} · ${c.protocol}",style=MaterialTheme.typography.bodySmall);Text(if(c.streamUrl.isBlank())"Χρειάζεται διεύθυνση ροής RTSP" else "Έτοιμη για σύνδεση",style=MaterialTheme.typography.labelSmall)};IconButton(onClick={editing=c}){Icon(Icons.Default.Edit,"Επεξεργασία")};IconButton(onClick={selected=c}){Icon(Icons.Default.PlayCircle,"Προβολή")};IconButton(onClick={cameras=cameras.filterNot{it.id==c.id};prefs.edit().putString("cameras",saveCameras(cameras)).apply()}){Icon(Icons.Default.Delete,"Διαγραφή")}}}}}
    }
   }
  }
  if(!unlocked) {
   Surface(
    modifier=Modifier.fillMaxSize(),
    color=MaterialTheme.colorScheme.background
   ) {
    Column(
     modifier=Modifier.fillMaxSize().padding(24.dp),
     verticalArrangement=Arrangement.Center,
     horizontalAlignment=Alignment.CenterHorizontally
    ) {
     Icon(Icons.Default.Lock,null,Modifier.size(48.dp),tint=MaterialTheme.colorScheme.primary)
     Spacer(Modifier.height(16.dp))
     Text("Κλείδωμα εφαρμογής",style=MaterialTheme.typography.headlineSmall,fontWeight=FontWeight.Bold)
     Text("Πληκτρολόγησε το PIN για να συνεχίσεις.",style=MaterialTheme.typography.bodyMedium)
     Spacer(Modifier.height(16.dp))
     OutlinedTextField(
      value=pinEntry,
      onValueChange={pinEntry=it.filter(Char::isDigit).take(8)},
      label={Text("PIN")},
      singleLine=true,
      visualTransformation=PasswordVisualTransformation(),
      keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.NumberPassword)
     )
     if(pinError.isNotBlank()) {
      Spacer(Modifier.height(8.dp))
      Text(pinError,color=MaterialTheme.colorScheme.error,style=MaterialTheme.typography.bodySmall)
     }
     Spacer(Modifier.height(16.dp))
     Button(
      onClick={
       val valid=verifyPin(pinEntry,prefs.getString("pin_salt",null),prefs.getString("pin_hash",null))
       if(valid){unlocked=true;pinEntry="";pinError=""}else{pinError="Λάθος PIN.";pinEntry=""}
      },
      modifier=Modifier.fillMaxWidth()
     ) { Text("Ξεκλείδωμα") }
    }
   }
  }
  if(showQuotaDialog) AlertDialog(
   onDismissRequest={showQuotaDialog=false},
   title={Text("Όριο χώρου εγγραφών")},
   text={Column(verticalArrangement=Arrangement.spacedBy(8.dp)){
    Text("Όταν ξεπεραστεί το όριο, διαγράφονται πρώτα τα παλαιότερα μη προστατευμένα βίντεο.")
    listOf(0,2,5,10,20,50,100).forEach { value ->
     Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically){
      RadioButton(selected=maxStorageGb==value,onClick={maxStorageGb=value;prefs.edit().putInt("recording_max_storage_gb",value).apply();showQuotaDialog=false})
      Text(if(value==0)"Χωρίς όριο" else "$value GB")
     }
    }
   }},
   confirmButton={TextButton(onClick={showQuotaDialog=false}){Text("Κλείσιμο")}}
  )
  if(showRetentionDialog) AlertDialog(
   onDismissRequest={showRetentionDialog=false},
   title={Text("Αυτόματη διαγραφή εγγραφών")},
   text={Column(verticalArrangement=Arrangement.spacedBy(8.dp)){
    listOf(0,7,14,30,60).forEach { days ->
     Row(verticalAlignment=Alignment.CenterVertically) {
      RadioButton(selected=retentionDays==days,onClick={
       retentionDays=days
       prefs.edit().putInt("recording_retention_days",days).apply()
       showRetentionDialog=false
      })
      Text(if(days==0)"Ποτέ" else "Μετά από $days ημέρες")
     }
    }
   }},
   confirmButton={TextButton(onClick={showRetentionDialog=false}){Text("Κλείσιμο")}}
  )
  if(pinSetup) AlertDialog(onDismissRequest={pinSetup=false},title={Text("Ρύθμιση PIN")},text={Column(verticalArrangement=Arrangement.spacedBy(8.dp)){OutlinedTextField(newPin,{newPin=it.filter(Char::isDigit).take(8)},label={Text("Νέο PIN (4–8 ψηφία)")},singleLine=true,visualTransformation=PasswordVisualTransformation(),keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.NumberPassword));OutlinedTextField(confirmPin,{confirmPin=it.filter(Char::isDigit).take(8)},label={Text("Επιβεβαίωση PIN")},singleLine=true,visualTransformation=PasswordVisualTransformation(),keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.NumberPassword));if(pinError.isNotBlank())Text(pinError,color=MaterialTheme.colorScheme.error,style=MaterialTheme.typography.bodySmall)}},confirmButton={TextButton(onClick={if(newPin.length<4||newPin!=confirmPin){pinError="Το PIN πρέπει να έχει 4–8 ίδια ψηφία και στις δύο καταχωρίσεις."}else{val salt=ByteArray(16).also{SecureRandom().nextBytes(it)};prefs.edit().putString("pin_salt",Base64.encodeToString(salt,Base64.NO_WRAP)).putString("pin_hash",pinHash(newPin,salt)).apply();pinSetup=false;pinError=""}}){Text("Αποθήκευση")}},dismissButton={TextButton(onClick={pinSetup=false}){Text("Άκυρο")}})
  if(showAdd) AddCameraDialog(onDismiss={showAdd=false}){c->cameras=cameras+c;prefs.edit().putString("cameras",saveCameras(cameras)).apply();showAdd=false}
  editing?.let { old -> AddCameraDialog(initial=old,onDismiss={editing=null}){updated->cameras=cameras.map{if(it.id==old.id)updated else it};prefs.edit().putString("cameras",saveCameras(cameras)).apply();editing=null} }
 }
}


@Composable private fun MultiCameraScreen(cameras:List<CameraEntry>){
 val context=LocalContext.current
 var visibleCount by remember { mutableIntStateOf(minOf(4,cameras.size).coerceAtLeast(1)) }
 var selectedCameraIds by remember(cameras.map{it.id}) {
  mutableStateOf(cameras.take(4).map{it.id})
 }
 val selectedCameras=cameras.filter{it.id in selectedCameraIds}
 LaunchedEffect(selectedCameras.size) {
  if(selectedCameras.isEmpty()) visibleCount=1
  else if(visibleCount>selectedCameras.size) visibleCount=selectedCameras.size
 }
 val visibleCameras=selectedCameras.take(visibleCount)
 val players= remember(visibleCameras.map{it.id}) {
  visibleCameras.map { camera ->
   ExoPlayer.Builder(context).build().apply {
    if(camera.streamUrl.isNotBlank()) {
     buildCameraMediaSource(context,camera.streamUrl,camera.username,camera.password)?.let{setMediaSource(it)}
     prepare();playWhenReady=true
    }
   }
  }
 }
 DisposableEffect(players){onDispose{players.forEach{it.release()}}}
 Column(Modifier.fillMaxSize().padding(8.dp),verticalArrangement=Arrangement.spacedBy(8.dp)){
  Text("Ταυτόχρονη προβολή",style=MaterialTheme.typography.titleLarge,fontWeight=FontWeight.Bold)
  Text("Επίλεξε τις κάμερες και πόσες θα εμφανίζονται ταυτόχρονα.",style=MaterialTheme.typography.bodySmall)
  cameras.forEach { camera ->
   Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically){
    Checkbox(
     checked=camera.id in selectedCameraIds,
     enabled=camera.id in selectedCameraIds || selectedCameraIds.size<4,
     onCheckedChange={checked->
      selectedCameraIds=if(checked) selectedCameraIds+camera.id else selectedCameraIds-camera.id
     }
    )
    Text(camera.name,style=MaterialTheme.typography.bodyMedium,maxLines=1)
   }
  }
  Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp)){
   listOf(1,2,4).forEach { count ->
    OutlinedButton(
     onClick={visibleCount=count},
     enabled=selectedCameras.size>=count,
     modifier=Modifier.weight(1f)
    ){
     Text(if(visibleCount==count)"✓ $count" else "$count")
    }
   }
  }
  if(selectedCameras.isEmpty()){
   Box(Modifier.weight(1f).fillMaxWidth(),contentAlignment=Alignment.Center){
    Text("Επίλεξε τουλάχιστον μία κάμερα.")
   }
  }else{
   val columns=if(visibleCount==1)1 else 2
   val rows=(visibleCameras.size+columns-1)/columns
   repeat(rows){r->
    Row(Modifier.weight(1f).fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp)){
     repeat(columns){c->
      val index=r*columns+c
      if(index<visibleCameras.size){
       Column(Modifier.weight(1f).fillMaxHeight()){
        Text(visibleCameras[index].name,style=MaterialTheme.typography.labelLarge,maxLines=1)
        if(visibleCameras[index].streamUrl.isBlank()){
         Card(Modifier.fillMaxSize()){Box(contentAlignment=Alignment.Center){Text("Δεν υπάρχει RTSP URL",style=MaterialTheme.typography.bodySmall)}}
        }else AndroidView(factory={ctx->PlayerView(ctx).apply{player=players[index];useController=true}},modifier=Modifier.fillMaxSize())
       }
      }else Spacer(Modifier.weight(1f))
     }
    }
   }
  }
 }
}

private class CameraRecorder(context: Context, private val streamUrl: String, private val username: String, private val password: String) {
    private val libVlc = LibVLC(context.applicationContext, arrayListOf("--rtsp-tcp", "--no-video-title-show"))
    private val mediaPlayer = MediaPlayer(libVlc)
    private var media: Media? = null

    fun start(output: File) {
        require(streamUrl.startsWith("rtsp://", ignoreCase = true)) {
            "Η εγγραφή είναι διαθέσιμη προς το παρόν μόνο για RTSP."
        }
        val sourceUrl = if (username.isNotBlank() && !streamUrl.substringAfter("://").substringBefore("/").contains("@")) {
            "rtsp://${Uri.encode(username)}:${Uri.encode(password)}@${streamUrl.removePrefix("rtsp://")}"
        } else streamUrl
        val recordingMedia = Media(libVlc, Uri.parse(sourceUrl))
        recordingMedia.addOption(":rtsp-tcp")
        recordingMedia.addOption(":sout=#std{access=file,mux=ts,dst=${output.absolutePath}}")
        recordingMedia.addOption(":sout-keep")
        mediaPlayer.media = recordingMedia
        recordingMedia.release()
        mediaPlayer.play()
    }

    fun stop() {
        mediaPlayer.stop()
    }

    fun release() {
        runCatching { mediaPlayer.stop() }
        mediaPlayer.release()
        libVlc.release()
    }
}


private fun exportRecordingToFolder(context: Context, file: File, treeUri: String?): String {
    if (treeUri.isNullOrBlank()) {
        return "Η εγγραφή αποθηκεύτηκε στην εσωτερική μνήμη της εφαρμογής."
    }
    val folder = DocumentFile.fromTreeUri(context, Uri.parse(treeUri))
        ?: error("Δεν είναι διαθέσιμος ο επιλεγμένος φάκελος.")
    require(folder.canWrite()) { "Δεν υπάρχει δικαίωμα εγγραφής στον επιλεγμένο φάκελο." }
    val target = folder.createFile("video/mp2t", file.name)
        ?: error("Δεν ήταν δυνατή η δημιουργία αρχείου στην κάρτα SD.")
    try {
        context.contentResolver.openOutputStream(target.uri, "w")?.use { output ->
            file.inputStream().use { input -> input.copyTo(output) }
        } ?: error("Δεν ήταν δυνατή η εγγραφή στην κάρτα SD.")
    } catch (error: Exception) {
        target.delete()
        throw error
    }
    return "Η εγγραφή αποθηκεύτηκε και στην επιλεγμένη κάρτα SD."
}

private fun cleanupOldRecordings(context: Context, retentionDays: Int, maxStorageGb: Int): String {
    val directory = recordingsDirectory(context)
    val recordings = directory.listFiles()
        ?.filter { it.isFile && it.extension.equals("ts", ignoreCase = true) }
        .orEmpty()
    var deletedCount = 0
    if (retentionDays > 0) {
        val cutoff = System.currentTimeMillis() - retentionDays * 24L * 60L * 60L * 1000L
        recordings.filter { it.lastModified() < cutoff && !File(it.absolutePath + ".keep").exists() }.forEach { file ->
            if (file.delete()) deletedCount++
        }
    }
    if (maxStorageGb > 0) {
        var currentBytes = directory.listFiles()?.filter { it.isFile && it.extension.equals("ts", true) }?.sumOf { it.length() } ?: 0L
        val limitBytes = maxStorageGb.toLong() * 1024L * 1024L * 1024L
        directory.listFiles()?.filter { it.isFile && it.extension.equals("ts", true) && !File(it.absolutePath + ".keep").exists() }
            ?.sortedBy { it.lastModified() }?.forEach { file ->
                if (currentBytes > limitBytes) {
                    val fileSize = file.length()
                    if (file.delete()) {
                        currentBytes -= fileSize
                        deletedCount++
                    }
                }
            }
    }
    val remaining = directory.listFiles()
        ?.filter { it.isFile && it.extension.equals("ts", ignoreCase = true) }
        .orEmpty()
    val totalBytes = remaining.sumOf { it.length() }
    val usedMb = totalBytes / (1024.0 * 1024.0)
    val sizeText = String.format(java.util.Locale.getDefault(), "%.1f MB", usedMb)
    val availableGb = directory.usableSpace / (1024.0 * 1024.0 * 1024.0)
    val totalGb = directory.totalSpace / (1024.0 * 1024.0 * 1024.0)
    val availableText = String.format(
        java.util.Locale.getDefault(),
        "%.1f GB διαθέσιμα από %.1f GB",
        availableGb,
        totalGb
    )
    val cleanupText = if (deletedCount > 0) {
        "Διαγράφηκαν $deletedCount παλιά βίντεο."
    } else {
        "Αρχεία: ${remaining.size}."
    }
    return "Χώρος εγγραφών: $sizeText · $cleanupText Ελεύθερος χώρος συσκευής: $availableText."
}

private fun recordingsDirectory(context: Context): File {
    val root = context.getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: context.filesDir
    return File(root, "MY-CAMERAS").apply { if (!exists()) mkdirs() }
}

private suspend fun testCameraConnection(camera: CameraEntry): String = withContext(Dispatchers.IO) {
    val rawUrl = camera.streamUrl.trim()
    require(rawUrl.isNotBlank()) { "Δεν έχει οριστεί διεύθυνση ροής." }
    val uri = Uri.parse(rawUrl)
    val host = uri.host?.takeIf { it.isNotBlank() } ?: camera.host.trim()
    require(host.isNotBlank()) { "Δεν είναι έγκυρη η διεύθυνση κάμερας." }

    if (rawUrl.startsWith("rtsp://", true)) {
        val port = if (uri.port > 0) uri.port else 554
        java.net.Socket().use { socket ->
            socket.connect(java.net.InetSocketAddress(host, port), 5000)
            socket.soTimeout = 5000
            val writer = socket.getOutputStream().bufferedWriter(Charsets.US_ASCII)
            val reader = socket.getInputStream().bufferedReader(Charsets.US_ASCII)
            val requestUri = rawUrl.substringBefore("#")
            writer.write("OPTIONS $requestUri RTSP/1.0\r\nCSeq: 1\r\nUser-Agent: MY-CAMERAS\r\n")
            if (camera.username.isNotBlank()) {
                val credentials = Base64.encodeToString(
                    "${camera.username}:${camera.password}".toByteArray(Charsets.UTF_8),
                    Base64.NO_WRAP
                )
                writer.write("Authorization: Basic $credentials\r\n")
            }
            writer.write("\r\n")
            writer.flush()
            val statusLine = reader.readLine().orEmpty()
            val statusCode = Regex("RTSP/\\d\\.\\d\\s+(\\d{3})").find(statusLine)?.groupValues?.get(1)?.toIntOrNull()
                ?: error("Η κάμερα απάντησε με μη αναγνωρίσιμη απόκριση.")
            when (statusCode) {
                in 200..299 -> "Επιτυχία: η κάμερα απάντησε μέσω RTSP (HTTP-like status $statusCode). Τα στοιχεία σύνδεσης έγιναν δεκτά για το OPTIONS."
                401, 403 -> "Η κάμερα είναι προσβάσιμη, αλλά ζητά διαφορετική πιστοποίηση (κωδικός $statusCode). Το RTSP Digest authentication δεν ελέγχεται από αυτή τη δοκιμή."
                else -> "Η κάμερα απάντησε μέσω RTSP με κωδικό $statusCode."
            }
        }
    } else if (rawUrl.startsWith("http://", true) || rawUrl.startsWith("https://", true)) {
        val connection = java.net.URL(rawUrl).openConnection() as java.net.HttpURLConnection
        try {
            connection.requestMethod = "HEAD"
            connection.connectTimeout = 5000
            connection.readTimeout = 5000
            if (camera.username.isNotBlank()) {
                val credentials = Base64.encodeToString(
                    "${camera.username}:${camera.password}".toByteArray(Charsets.UTF_8),
                    Base64.NO_WRAP
                )
                connection.setRequestProperty("Authorization", "Basic $credentials")
            }
            val code = connection.responseCode
            when (code) {
                in 200..299 -> "Επιτυχία: ο διακομιστής ροής απάντησε (HTTP $code)."
                401, 403 -> "Η διεύθυνση είναι προσβάσιμη, αλλά η πρόσβαση απορρίφθηκε (HTTP $code)."
                else -> "Ο διακομιστής απάντησε με HTTP $code."
            }
        } finally {
            connection.disconnect()
        }
    } else {
        error("Δεν υποστηρίζεται αυτός ο τύπος διεύθυνσης.")
    }
}


private suspend fun checkOnvifMotionSupport(camera: CameraEntry): String = withContext(Dispatchers.IO) {
    val endpoint = camera.address.trim()
    require(endpoint.startsWith("http://") || endpoint.startsWith("https://")) {
        "Δεν υπάρχει έγκυρη διεύθυνση ONVIF."
    }
    val capabilitiesEnvelope = """<?xml version="1.0" encoding="UTF-8"?>
        <s:Envelope xmlns:s="http://www.w3.org/2003/05/soap-envelope"
          xmlns:tds="http://www.onvif.org/ver10/device/wsdl">
          ${onvifSecurityHeader(camera)}
          <s:Body><tds:GetCapabilities><tds:Category>All</tds:Category></tds:GetCapabilities></s:Body>
        </s:Envelope>""".trimIndent()
    val connection = java.net.URL(endpoint).openConnection() as java.net.HttpURLConnection
    val response = try {
        connection.requestMethod = "POST"
        connection.connectTimeout = 5000
        connection.readTimeout = 7000
        connection.doOutput = true
        connection.setRequestProperty(
            "Content-Type",
            "application/soap+xml; charset=utf-8; action=\"http://www.onvif.org/ver10/device/wsdl/GetCapabilities\""
        )
        if (camera.username.isNotBlank()) {
            val credentials = Base64.encodeToString(
                "${camera.username}:${camera.password}".toByteArray(Charsets.UTF_8),
                Base64.NO_WRAP
            )
            connection.setRequestProperty("Authorization", "Basic $credentials")
        }
        connection.outputStream.use { it.write(capabilitiesEnvelope.toByteArray(Charsets.UTF_8)) }
        val code = connection.responseCode
        val stream = if (code in 200..299) connection.inputStream else connection.errorStream
        val body = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
        check(code in 200..299) { "ONVIF HTTP $code: ${body.take(180)}" }
        body
    } finally {
        connection.disconnect()
    }
    val eventsBlock = Regex(
        "<(?:\\w+:)?Events\\b[^>]*>(.*?)</(?:\\w+:)?Events>",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
    ).find(response)?.groupValues?.get(1)
        ?: return@withContext "Η κάμερα δεν δηλώνει ONVIF Events service. Η ανίχνευση κίνησης μέσω ONVIF δεν επιβεβαιώθηκε."
    val eventsUrl = Regex(
        "<(?:\\w+:)?XAddr[^>]*>(.*?)</(?:\\w+:)?XAddr>",
        RegexOption.IGNORE_CASE
    ).find(eventsBlock)?.groupValues?.get(1)?.trim()
        ?: return@withContext "Η κάμερα δηλώνει Events, αλλά δεν επέστρεψε διεύθυνση υπηρεσίας."
    val eventsEnvelope = """<?xml version="1.0" encoding="UTF-8"?>
        <s:Envelope xmlns:s="http://www.w3.org/2003/05/soap-envelope"
          xmlns:tev="http://www.onvif.org/ver10/events/wsdl">
          ${onvifSecurityHeader(camera)}
          <s:Body><tev:GetEventProperties/></s:Body>
        </s:Envelope>""".trimIndent()
    val eventsConnection = java.net.URL(eventsUrl).openConnection() as java.net.HttpURLConnection
    try {
        eventsConnection.requestMethod = "POST"
        eventsConnection.connectTimeout = 5000
        eventsConnection.readTimeout = 7000
        eventsConnection.doOutput = true
        eventsConnection.setRequestProperty(
            "Content-Type",
            "application/soap+xml; charset=utf-8; action=\"http://www.onvif.org/ver10/events/wsdl/GetEventProperties\""
        )
        if (camera.username.isNotBlank()) {
            val credentials = Base64.encodeToString(
                "${camera.username}:${camera.password}".toByteArray(Charsets.UTF_8),
                Base64.NO_WRAP
            )
            eventsConnection.setRequestProperty("Authorization", "Basic $credentials")
        }
        eventsConnection.outputStream.use { it.write(eventsEnvelope.toByteArray(Charsets.UTF_8)) }
        val code = eventsConnection.responseCode
        val stream = if (code in 200..299) eventsConnection.inputStream else eventsConnection.errorStream
        val body = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
        check(code in 200..299) { "Events HTTP $code: ${body.take(180)}" }
        val mentionsMotion = Regex("Motion|CellMotion|IsMotion", RegexOption.IGNORE_CASE).containsMatchIn(body)
        if (mentionsMotion) {
            "Η κάμερα παρέχει ONVIF Events και αναφέρει συμβάντα κίνησης. Απαιτείται δοκιμή πραγματικής ειδοποίησης."
        } else {
            "Η κάμερα παρέχει ONVIF Events, αλλά δεν εντοπίστηκε σαφές συμβάν κίνησης στις δηλωμένες ιδιότητες."
        }
    } finally {
        eventsConnection.disconnect()
    }
}


private data class OnvifPullPointSubscription(val address: String)

private suspend fun onvifSoapRequest(camera: CameraEntry, endpoint: String, action: String, body: String): String =
    withContext(Dispatchers.IO) {
        val envelope = """<?xml version="1.0" encoding="UTF-8"?>
            <s:Envelope xmlns:s="http://www.w3.org/2003/05/soap-envelope"
              xmlns:tev="http://www.onvif.org/ver10/events/wsdl"
              xmlns:tds="http://www.onvif.org/ver10/device/wsdl">
              ${onvifSecurityHeader(camera)}
              <s:Body>$body</s:Body>
            </s:Envelope>""".trimIndent()
        val connection = java.net.URL(endpoint).openConnection() as java.net.HttpURLConnection
        try {
            connection.requestMethod = "POST"
            connection.connectTimeout = 7000
            connection.readTimeout = 22000
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/soap+xml; charset=utf-8; action=\"$action\"")
            if (camera.username.isNotBlank()) {
                val credentials = Base64.encodeToString(
                    "${camera.username}:${camera.password}".toByteArray(Charsets.UTF_8),
                    Base64.NO_WRAP
                )
                connection.setRequestProperty("Authorization", "Basic $credentials")
            }
            connection.outputStream.use { it.write(envelope.toByteArray(Charsets.UTF_8)) }
            val code = connection.responseCode
            val response = (if (code in 200..299) connection.inputStream else connection.errorStream)
                ?.bufferedReader()?.use { it.readText() }.orEmpty()
            check(code in 200..299) { "ONVIF HTTP $code: ${response.take(220)}" }
            response
        } finally {
            connection.disconnect()
        }
    }

private suspend fun createOnvifPullPointSubscription(camera: CameraEntry): OnvifPullPointSubscription {
    val capabilities = onvifSoapRequest(
        camera, camera.address.trim(),
        "http://www.onvif.org/ver10/device/wsdl/GetCapabilities",
        "<tds:GetCapabilities><tds:Category>All</tds:Category></tds:GetCapabilities>"
    )
    val eventsBlock = Regex(
        "<(?:\\w+:)?Events\\b[^>]*>(.*?)</(?:\\w+:)?Events>",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
    ).find(capabilities)?.groupValues?.get(1) ?: error("Η κάμερα δεν δηλώνει ONVIF Events.")
    val eventsEndpoint = Regex(
        "<(?:\\w+:)?XAddr[^>]*>(.*?)</(?:\\w+:)?XAddr>", RegexOption.IGNORE_CASE
    ).find(eventsBlock)?.groupValues?.get(1)?.trim() ?: error("Δεν βρέθηκε διεύθυνση ONVIF Events.")
    val response = onvifSoapRequest(
        camera, eventsEndpoint,
        "http://www.onvif.org/ver10/events/wsdl/CreatePullPointSubscription",
        "<tev:CreatePullPointSubscription><tev:InitialTerminationTime>PT5M</tev:InitialTerminationTime></tev:CreatePullPointSubscription>"
    )
    val reference = Regex(
        "<(?:\\w+:)?SubscriptionReference\\b[^>]*>(.*?)</(?:\\w+:)?SubscriptionReference>",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
    ).find(response)?.groupValues?.get(1) ?: error("Η κάμερα δεν επέστρεψε PullPoint subscription.")
    val address = Regex(
        "<(?:\\w+:)?Address[^>]*>(.*?)</(?:\\w+:)?Address>", RegexOption.IGNORE_CASE
    ).find(reference)?.groupValues?.get(1)?.trim() ?: error("Δεν βρέθηκε διεύθυνση PullPoint.")
    return OnvifPullPointSubscription(address)
}

private suspend fun pullOnvifMessages(camera: CameraEntry, subscription: OnvifPullPointSubscription): String =
    onvifSoapRequest(
        camera, subscription.address,
        "http://www.onvif.org/ver10/events/wsdl/PullPointSubscription/PullMessages",
        "<tev:PullMessages><tev:Timeout>PT15S</tev:Timeout><tev:MessageLimit>10</tev:MessageLimit></tev:PullMessages>"
    )

private suspend fun monitorOnvifMotion(
    camera: CameraEntry,
    context: Context,
    onStatus: (String) -> Unit
) {
    var subscription: OnvifPullPointSubscription? = null
    var subscriptionCreatedAt = 0L
    var motionWasActive = false
    var retryDelayMs = 5_000L

    while (kotlin.coroutines.coroutineContext.isActive) {
        try {
            if (subscription == null || System.currentTimeMillis() - subscriptionCreatedAt >= 4 * 60 * 1000L) {
                subscription = createOnvifPullPointSubscription(camera)
                subscriptionCreatedAt = System.currentTimeMillis()
                onStatus("Ενεργή παρακολούθηση ONVIF συμβάντων…")
            }

            val events = pullOnvifMessages(camera, subscription)
            val motionIsActive = containsActiveMotionEvent(events)
            if (motionIsActive && !motionWasActive) {
                showMotionNotification(context, camera)
                onStatus(if (snapshotPathAvailable(context, camera)) "Εντοπίστηκε κίνηση · αποθηκεύτηκε στιγμιότυπο." else "Εντοπίστηκε κίνηση · στάλθηκε ειδοποίηση.")
            } else if (!motionIsActive && motionWasActive) {
                onStatus("Η κίνηση σταμάτησε.")
            }
            motionWasActive = motionIsActive
            retryDelayMs = 5_000L
        } catch (error: kotlinx.coroutines.CancellationException) {
            throw error
        } catch (error: Exception) {
            subscription = null
            onStatus("Προσωρινή απώλεια σύνδεσης. Νέα προσπάθεια σε " + (retryDelayMs / 1000) + " sec.")
            delay(retryDelayMs)
            retryDelayMs = (retryDelayMs * 2).coerceAtMost(60_000L)
        }
    }
}

class MotionMonitoringService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val monitoringJobs = mutableMapOf<String, Job>()
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP_CAMERA) {
            val cameraId = intent.getStringExtra(EXTRA_ID)
            if (cameraId != null) monitoringJobs.remove(cameraId)?.cancel()
            if (monitoringJobs.isEmpty()) stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_STOP) {
            monitoringJobs.values.forEach { it.cancel() }
            monitoringJobs.clear()
            stopSelf()
            return START_NOT_STICKY
        }
        val camera = runCatching {
            CameraEntry(
                id = intent?.getStringExtra(EXTRA_ID) ?: error("Missing camera ID"),
                name = intent.getStringExtra(EXTRA_NAME) ?: error("Missing camera name"),
                host = intent.getStringExtra(EXTRA_HOST).orEmpty(),
                port = intent.getStringExtra(EXTRA_PORT).orEmpty(),
                protocol = "ONVIF",
                address = intent.getStringExtra(EXTRA_ADDRESS) ?: error("Missing ONVIF address"),
                streamUrl = intent.getStringExtra(EXTRA_STREAM).orEmpty(),
                username = intent.getStringExtra(EXTRA_USERNAME).orEmpty(),
                password = intent.getStringExtra(EXTRA_PASSWORD).orEmpty()
            )
        }.getOrElse { stopSelf(startId); return START_NOT_STICKY }
        createChannel()
        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentTitle("MY CAMERAS · Παρακολούθηση κίνησης")
            .setContentText("Ενεργές κάμερες: ${monitoringJobs.size.coerceAtLeast(1)}")
            .setOngoing(true).build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else startForeground(NOTIFICATION_ID, notification)
        if (monitoringJobs[camera.id]?.isActive != true) {
            monitoringJobs[camera.id] = serviceScope.launch {
                try { monitorOnvifMotion(camera, this@MotionMonitoringService) { } }
                catch (error: kotlinx.coroutines.CancellationException) { throw error }
                catch (_: Exception) { monitoringJobs.remove(camera.id); if (monitoringJobs.isEmpty()) stopSelf() }
            }
        }
        return START_REDELIVER_INTENT
    }
    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(NotificationChannel(CHANNEL, "Παρακολούθηση καμερών", NotificationManager.IMPORTANCE_LOW))
        }
    }
    override fun onDestroy() {
        monitoringJobs.values.forEach { it.cancel() }
        monitoringJobs.clear()
        serviceScope.cancel()
        super.onDestroy()
    }
    companion object {
        const val ACTION_STOP = "com.mycameras.app.STOP_MOTION_MONITOR"
        const val ACTION_STOP_CAMERA = "com.mycameras.app.STOP_CAMERA_MOTION_MONITOR"
        const val CHANNEL = "camera_motion_service"
        const val NOTIFICATION_ID = 7102
        const val EXTRA_ID = "camera_id"
        const val EXTRA_NAME = "camera_name"
        const val EXTRA_HOST = "camera_host"
        const val EXTRA_PORT = "camera_port"
        const val EXTRA_ADDRESS = "camera_address"
        const val EXTRA_STREAM = "camera_stream"
        const val EXTRA_USERNAME = "camera_username"
        const val EXTRA_PASSWORD = "camera_password"
    }
}

private fun startMotionMonitoring(context: Context, camera: CameraEntry) {
    val monitorPrefs = context.getSharedPreferences("my_cameras_monitor_state", Context.MODE_PRIVATE)
    val activeIds = monitorPrefs.getStringSet("camera_ids", emptySet()).orEmpty().toMutableSet()
    activeIds.add(camera.id)
    monitorPrefs.edit().putStringSet("camera_ids", activeIds).apply()
    val intent = Intent(context, MotionMonitoringService::class.java).apply {
        putExtra(MotionMonitoringService.EXTRA_ID, camera.id)
        putExtra(MotionMonitoringService.EXTRA_NAME, camera.name)
        putExtra(MotionMonitoringService.EXTRA_HOST, camera.host)
        putExtra(MotionMonitoringService.EXTRA_PORT, camera.port)
        putExtra(MotionMonitoringService.EXTRA_ADDRESS, camera.address)
        putExtra(MotionMonitoringService.EXTRA_STREAM, camera.streamUrl)
        putExtra(MotionMonitoringService.EXTRA_USERNAME, camera.username)
        putExtra(MotionMonitoringService.EXTRA_PASSWORD, camera.password)
    }
    if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent) else context.startService(intent)
}

private fun stopMotionMonitoring(context: Context, cameraId: String) {
    val monitorPrefs = context.getSharedPreferences("my_cameras_monitor_state", Context.MODE_PRIVATE)
    val activeIds = monitorPrefs.getStringSet("camera_ids", emptySet()).orEmpty().toMutableSet()
    activeIds.remove(cameraId)
    monitorPrefs.edit().putStringSet("camera_ids", activeIds).apply()
    val intent = Intent(context, MotionMonitoringService::class.java).apply {
        action = MotionMonitoringService.ACTION_STOP_CAMERA
        putExtra(MotionMonitoringService.EXTRA_ID, cameraId)
    }
    context.startService(intent)
}
class MotionMonitoringBootReceiver : android.content.BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        val pending = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                val state = context.getSharedPreferences("my_cameras_monitor_state", Context.MODE_PRIVATE)
                val activeIds = state.getStringSet("camera_ids", emptySet()).orEmpty()
                if (activeIds.isEmpty()) return@launch
                val prefs = securePrefs(context)
                val cameras = loadCameras(prefs.getString("cameras", "[]") ?: "[]")
                cameras.filter { it.id in activeIds && it.protocol == "ONVIF" && it.address.isNotBlank() }
                    .forEach { camera ->
                        val serviceIntent = Intent(context, MotionMonitoringService::class.java).apply {
                            putExtra(MotionMonitoringService.EXTRA_ID, camera.id)
                            putExtra(MotionMonitoringService.EXTRA_NAME, camera.name)
                            putExtra(MotionMonitoringService.EXTRA_HOST, camera.host)
                            putExtra(MotionMonitoringService.EXTRA_PORT, camera.port)
                            putExtra(MotionMonitoringService.EXTRA_ADDRESS, camera.address)
                            putExtra(MotionMonitoringService.EXTRA_STREAM, camera.streamUrl)
                            putExtra(MotionMonitoringService.EXTRA_USERNAME, camera.username)
                            putExtra(MotionMonitoringService.EXTRA_PASSWORD, camera.password)
                        }
                        if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(serviceIntent)
                        else context.startService(serviceIntent)
                    }
            } finally {
                pending.finish()
            }
        }
    }
}

private fun containsActiveMotionEvent(xml: String): Boolean {
    return runCatching {
        val parser = android.util.Xml.newPullParser()
        parser.setInput(java.io.StringReader(xml))
        var notificationDepth = -1
        var topicDepth = -1
        var topic = StringBuilder()
        var motionActive = false
        var eventActive = false

        while (parser.eventType != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
            when (parser.eventType) {
                org.xmlpull.v1.XmlPullParser.START_TAG -> {
                    val tag = parser.name.substringAfter(':')
                    if (tag.equals("NotificationMessage", ignoreCase = true)) {
                        notificationDepth = parser.depth
                        topicDepth = -1
                        topic = StringBuilder()
                        motionActive = false
                    } else if (notificationDepth >= 0) {
                        if (tag.equals("Topic", ignoreCase = true)) topicDepth = parser.depth
                        if (tag.equals("SimpleItem", ignoreCase = true)) {
                            val itemName = parser.getAttributeValue(null, "Name").orEmpty()
                            val itemValue = parser.getAttributeValue(null, "Value").orEmpty()
                            if (itemName.contains("Motion", ignoreCase = true)) {
                                motionActive = itemValue.equals("true", true) || itemValue == "1"
                            }
                        }
                    }
                }
                org.xmlpull.v1.XmlPullParser.TEXT -> {
                    if (notificationDepth >= 0 && topicDepth >= 0) topic.append(parser.text)
                }
                org.xmlpull.v1.XmlPullParser.END_TAG -> {
                    val tag = parser.name.substringAfter(':')
                    if (tag.equals("Topic", ignoreCase = true)) topicDepth = -1
                    if (tag.equals("NotificationMessage", ignoreCase = true) &&
                        notificationDepth == parser.depth
                    ) {
                        val isMotionTopic = topic.contains("Motion", ignoreCase = true) ||
                            topic.contains("CellMotion", ignoreCase = true)
                        if (isMotionTopic && motionActive) eventActive = true
                        notificationDepth = -1
                    }
                }
            }
            parser.next()
        }
        eventActive
    }.getOrDefault(false)
}

private fun loadMotionEvents(context: Context): List<JSONObject> {
    val raw = context.getSharedPreferences("my_cameras_motion_history", Context.MODE_PRIVATE)
        .getString("events", "[]") ?: "[]"
    return runCatching {
        val array = JSONArray(raw)
        (0 until array.length()).map { array.getJSONObject(it) }
            .sortedByDescending { it.optLong("timestamp") }
    }.getOrDefault(emptyList())
}

private suspend fun captureOnvifMotionSnapshot(context: Context, camera: CameraEntry): String? =
    withContext(Dispatchers.IO) {
        runCatching {
            val capabilities = onvifSoapRequest(
                camera, camera.address.trim(),
                "http://www.onvif.org/ver10/device/wsdl/GetCapabilities",
                "<tds:GetCapabilities><tds:Category>Media</tds:Category></tds:GetCapabilities>"
            )
            val mediaBlock = Regex(
                "<(?:\\w+:)?Media\\b[^>]*>(.*?)</(?:\\w+:)?Media>",
                setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
            ).find(capabilities)?.groupValues?.get(1) ?: error("No ONVIF Media service")
            val mediaUrl = Regex(
                "<(?:\\w+:)?XAddr[^>]*>(.*?)</(?:\\w+:)?XAddr>", RegexOption.IGNORE_CASE
            ).find(mediaBlock)?.groupValues?.get(1)?.trim()?.let(::xmlUnescape)
                ?: error("No ONVIF Media endpoint")
            val profiles = onvifSoapRequest(
                camera, mediaUrl,
                "http://www.onvif.org/ver10/media/wsdl/GetProfiles",
                "<trt:GetProfiles/>"
            )
            val profileToken = selectOnvifProfileToken(profiles)
            val snapshotResponse = onvifSoapRequest(
                camera, mediaUrl,
                "http://www.onvif.org/ver10/media/wsdl/GetSnapshotUri",
                "<trt:GetSnapshotUri><trt:ProfileToken>${xmlEscape(profileToken)}</trt:ProfileToken></trt:GetSnapshotUri>"
            )
            val snapshotUrl = Regex(
                "<(?:\\w+:)?Uri[^>]*>(.*?)</(?:\\w+:)?Uri>", RegexOption.IGNORE_CASE
            ).find(snapshotResponse)?.groupValues?.get(1)?.trim()?.let(::xmlUnescape)
                ?: error("Camera did not return a snapshot URI")
            val connection = java.net.URL(snapshotUrl).openConnection() as java.net.HttpURLConnection
            try {
                connection.connectTimeout = 7000
                connection.readTimeout = 10000
                if (camera.username.isNotBlank()) {
                    val credentials = Base64.encodeToString(
                        "${camera.username}:${camera.password}".toByteArray(Charsets.UTF_8),
                        Base64.NO_WRAP
                    )
                    connection.setRequestProperty("Authorization", "Basic $credentials")
                }
                check(connection.responseCode in 200..299) { "Snapshot HTTP ${connection.responseCode}" }
                val directory = File(
                    context.getExternalFilesDir(Environment.DIRECTORY_PICTURES) ?: context.filesDir,
                    "MY-CAMERAS-MOTION"
                ).apply { mkdirs() }
                val target = File(directory, "motion-${camera.id}-${System.currentTimeMillis()}.jpg")
                connection.inputStream.use { input -> target.outputStream().use { output -> input.copyTo(output) } }
                target.absolutePath
            } finally {
                connection.disconnect()
            }
        }.getOrNull()
    }

private fun snapshotPathAvailable(context: Context, camera: CameraEntry): Boolean {
    val latestSnapshot = loadMotionEvents(context)
        .firstOrNull { it.optString("cameraId") == camera.id }
        ?.optString("snapshotPath")
        ?.takeIf { it.isNotBlank() }
    return latestSnapshot?.let { File(it).isFile } == true
}

private fun recordMotionEvent(context: Context, camera: CameraEntry, snapshotPath: String?) {
    val prefs = context.getSharedPreferences("my_cameras_motion_history", Context.MODE_PRIVATE)
    val existing = runCatching { JSONArray(prefs.getString("events", "[]") ?: "[]") }
        .getOrDefault(JSONArray())
    val updated = JSONArray()
    updated.put(JSONObject()
        .put("cameraId", camera.id)
        .put("cameraName", camera.name)
        .put("timestamp", System.currentTimeMillis())
        .put("snapshotPath", snapshotPath.orEmpty()))
    for (index in 0 until minOf(existing.length(), 199)) {
        updated.put(existing.getJSONObject(index))
    }
    prefs.edit().putString("events", updated.toString()).apply()
}

private suspend fun showMotionNotification(context: Context, camera: CameraEntry) {
    val snapshotPath = captureOnvifMotionSnapshot(context, camera)
    recordMotionEvent(context, camera, snapshotPath)
    val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    val channelId = "camera_motion_events"
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        manager.createNotificationChannel(
            NotificationChannel(channelId, "Ανίχνευση κίνησης", NotificationManager.IMPORTANCE_HIGH)
        )
    }
    if (Build.VERSION.SDK_INT >= 33 &&
        context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
    ) return
    val builder = Notification.Builder(context, channelId)
    manager.notify(
        camera.id.hashCode() and 0x7fffffff,
        builder.setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("Κίνηση: ${camera.name}")
            .setContentText(if (snapshotPath != null) "Αποθηκεύτηκε αυτόματο στιγμιότυπο." else "Η κάμερα ανέφερε συμβάν κίνησης.")
            .setAutoCancel(true)
            .build()
    )
}

@Composable private fun LiveCameraScreen(camera:CameraEntry, snapshotFolder:String?, retentionDays:Int, maxStorageGb:Int){
 var error by remember{mutableStateOf("")}
 var connectionStatus by remember{mutableStateOf("Αναμονή σύνδεσης")}
 var testMessage by remember(camera.id){mutableStateOf("")}
 var testingConnection by remember(camera.id){mutableStateOf(false)}
 var isRecording by remember(camera.id){mutableStateOf(false)}
 var recordingMessage by remember(camera.id){mutableStateOf("")}
 var showRecordings by remember{mutableStateOf(false)}
 val appContext=LocalContext.current
 val exportScope=rememberCoroutineScope()
 var recordings by remember(camera.id){mutableStateOf(recordingsDirectory(appContext).listFiles()?.filter{it.isFile && it.extension.equals("ts",true)}?.sortedByDescending{it.lastModified()}.orEmpty())}
 var activeRecorder by remember(camera.id){mutableStateOf<CameraRecorder?>(null)}
 var activeRecordingFile by remember(camera.id){mutableStateOf<File?>(null)}
 var playbackFile by remember{mutableStateOf<File?>(null)}
 DisposableEffect(camera.id) {
  onDispose {
   val recorder = activeRecorder
   val recordingFile = activeRecordingFile
   runCatching {
    recorder?.stop()
    recorder?.release()
    if (recordingFile != null && recordingFile.isFile && recordingFile.length() > 0L) {
     exportRecordingToFolder(appContext, recordingFile, snapshotFolder)
     cleanupOldRecordings(appContext, retentionDays, maxStorageGb)
    } else {
     recordingFile?.delete()
    }
   }
   activeRecorder = null
   activeRecordingFile = null
  }
 }
 var retryAttempt by remember{mutableIntStateOf(0)}
 var audioEnabled by remember(camera.id){mutableStateOf(true)}
  var qualityLimit by remember(camera.id){mutableIntStateOf(0)}
  var surfaceView by remember{mutableStateOf<SurfaceView?>(null)}
 val player= remember(camera.id){
  ExoPlayer.Builder(appContext).build().apply {
   val raw=camera.streamUrl.trim()
   if(raw.isNotBlank()){
    val mediaSource=buildCameraMediaSource(appContext,raw,camera.username,camera.password)
    if(mediaSource!=null){setMediaSource(mediaSource);prepare();playWhenReady=true}else error="Μη υποστηριζόμενη διεύθυνση ροής"
   }
   addListener(object:Player.Listener{override fun onPlaybackStateChanged(playbackState:Int){connectionStatus=when(playbackState){Player.STATE_BUFFERING->"Σύνδεση / φόρτωση εικόνας…";Player.STATE_READY->{retryAttempt=0;error="";"Συνδεδεμένη"};Player.STATE_ENDED->"Η ροή ολοκληρώθηκε";else->connectionStatus}};override fun onPlayerError(e:androidx.media3.common.PlaybackException){error=e.message?:"Αποτυχία σύνδεσης";connectionStatus="Χωρίς σύνδεση · επαναπροσπάθεια σε λίγο";retryAttempt++}})
  }
 }
 DisposableEffect(player){onDispose{player.release()}}
 LaunchedEffect(player,retryAttempt){if(retryAttempt>0){val attempt=retryAttempt;delay((5000L*(1L shl (attempt-1).coerceAtMost(2))).coerceAtMost(20000L));if(retryAttempt==attempt){error="";player.stop();player.clearMediaItems();val raw=camera.streamUrl.trim();val source=buildCameraMediaSource(appContext,raw,camera.username,camera.password);if(source!=null){player.setMediaSource(source);player.prepare();player.playWhenReady=true}else{error="Μη υποστηριζόμενη διεύθυνση ροής";connectionStatus="Μη υποστηριζόμενη ροή"}}}}
 Column(Modifier.fillMaxSize().padding(12.dp),verticalArrangement=Arrangement.spacedBy(8.dp)){
  Text(camera.name,style=MaterialTheme.typography.headlineSmall,fontWeight=FontWeight.Bold)
  Text(connectionStatus,style=MaterialTheme.typography.bodySmall,color=if(connectionStatus=="Συνδεδεμένη")MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.secondary)
  OutlinedButton(
   onClick={
    testingConnection=true
    testMessage="Έλεγχος σύνδεσης…"
    exportScope.launch {
     testMessage=runCatching { testCameraConnection(camera) }
      .getOrElse { "Αποτυχία ελέγχου: ${it.message ?: "Άγνωστο σφάλμα"}" }
     testingConnection=false
    }
   },
   enabled=!testingConnection && camera.streamUrl.isNotBlank(),
   modifier=Modifier.fillMaxWidth()
  ) {
   if(testingConnection) CircularProgressIndicator(Modifier.size(18.dp),strokeWidth=2.dp)
   else Icon(Icons.Default.NetworkCheck,null)
   Spacer(Modifier.width(8.dp))
   Text(if(testingConnection) "Έλεγχος…" else "Έλεγχος σύνδεσης κάμερας")
  }
  if(testMessage.isNotBlank()) Text(testMessage,style=MaterialTheme.typography.bodySmall,color=if(testMessage.startsWith("Επιτυχία")) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.secondary)
  if(camera.streamUrl.isBlank()) {
   Card(Modifier.fillMaxWidth()){Column(Modifier.padding(18.dp)){Text("Δεν έχει οριστεί διεύθυνση RTSP.");Text("Άνοιξε επεξεργασία κάμερας και πρόσθεσε το πλήρες RTSP URL.",style=MaterialTheme.typography.bodySmall)}}
  } else {
   AndroidView(factory={ctx->PlayerView(ctx).apply{this.player=player;useController=true;surfaceView=videoSurfaceView as? SurfaceView}},update={view->view.player=player;surfaceView=view.videoSurfaceView as? SurfaceView},modifier=Modifier.fillMaxWidth().aspectRatio(16f/9f))
    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp),verticalAlignment=Alignment.CenterVertically) {
     OutlinedButton(onClick={audioEnabled=!audioEnabled;player.volume=if(audioEnabled)1f else 0f},modifier=Modifier.weight(1f)) {
      Icon(if(audioEnabled) Icons.Default.VolumeUp else Icons.Default.VolumeOff,null)
      Spacer(Modifier.width(6.dp));Text(if(audioEnabled)"Ήχος ενεργός" else "Σίγαση")
     }
     var showQualityOptions by remember(camera.id){mutableStateOf(false)}
     Box(Modifier.weight(1f)) {
      OutlinedButton(onClick={showQualityOptions=true},modifier=Modifier.fillMaxWidth()) {
       Icon(Icons.Default.HighQuality,null);Spacer(Modifier.width(6.dp))
       Text(when(qualityLimit){1->"Έως 720p";2->"Έως 480p";else->"Αυτόματη ποιότητα"})
      }
      DropdownMenu(expanded=showQualityOptions,onDismissRequest={showQualityOptions=false}) {
       DropdownMenuItem(text={Text("Αυτόματη ποιότητα")},onClick={qualityLimit=0;player.trackSelectionParameters=player.trackSelectionParameters.buildUpon().clearVideoSizeConstraints().build();showQualityOptions=false})
       DropdownMenuItem(text={Text("Έως 720p")},onClick={qualityLimit=1;player.trackSelectionParameters=player.trackSelectionParameters.buildUpon().setMaxVideoSize(1280,720).build();showQualityOptions=false})
       DropdownMenuItem(text={Text("Έως 480p")},onClick={qualityLimit=2;player.trackSelectionParameters=player.trackSelectionParameters.buildUpon().setMaxVideoSize(854,480).build();showQualityOptions=false})
      }
     }
    }
   OutlinedButton(onClick={captureCameraFrame(appContext,surfaceView,snapshotFolder)},enabled=surfaceView!=null&&player.isPlaying,modifier=Modifier.fillMaxWidth()){
    Icon(Icons.Default.PhotoCamera,null);Spacer(Modifier.width(8.dp));Text("Λήψη στιγμιότυπου")
   }
   if(camera.streamUrl.startsWith("rtsp://",true)) {
    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
     Button(onClick={
      if(!isRecording) {
       runCatching {
        val folder=recordingsDirectory(appContext)
        val output=File(folder,"REC-${System.currentTimeMillis()}.ts")
        val recorder=CameraRecorder(appContext,camera.streamUrl,camera.username,camera.password)
        recorder.start(output)
        activeRecordingFile=output
        activeRecorder=recorder
        isRecording=true
        recordingMessage="Η εγγραφή ξεκίνησε. Η κάμερα πρέπει να επιτρέπει δεύτερη σύνδεση RTSP."
       }.onFailure { recordingMessage="Αποτυχία έναρξης εγγραφής: ${it.message}" }
      } else {
       val stoppedRecorder = activeRecorder
       val completedFile = activeRecordingFile
       runCatching {
        stoppedRecorder?.stop()
        stoppedRecorder?.release()
        recordingMessage = if (completedFile != null && completedFile.isFile && completedFile.length() > 0L) {
         val exportResult = exportRecordingToFolder(appContext, completedFile, snapshotFolder)
         val cleanupResult = cleanupOldRecordings(appContext, retentionDays, maxStorageGb)
         "$exportResult $cleanupResult"
        } else {
         completedFile?.delete()
         "Η εγγραφή σταμάτησε, αλλά δεν δημιουργήθηκε έγκυρο αρχείο βίντεο."
        }
       }.onFailure { recordingMessage = "Η εγγραφή σταμάτησε. Αποτυχία αποθήκευσης: ${it.message}" }
       activeRecorder=null
       activeRecordingFile=null
       isRecording=false
       recordings=recordingsDirectory(appContext).listFiles()?.filter{it.isFile && it.extension.equals("ts",true)}?.sortedByDescending{it.lastModified()}.orEmpty()
      }
     },modifier=Modifier.weight(1f),colors=if(isRecording) ButtonDefaults.buttonColors(containerColor=MaterialTheme.colorScheme.error) else ButtonDefaults.buttonColors()) {
      Icon(if(isRecording) Icons.Default.Stop else Icons.Default.FiberManualRecord,null)
      Spacer(Modifier.width(6.dp));Text(if(isRecording)"STOP REC" else "REC")
     }
     OutlinedButton(onClick={recordings=recordingsDirectory(appContext).listFiles()?.filter{it.isFile && it.extension.equals("ts",true)}?.sortedByDescending{it.lastModified()}.orEmpty();showRecordings=true},modifier=Modifier.weight(1f)) {
      Icon(Icons.Default.VideoLibrary,null);Spacer(Modifier.width(6.dp));Text("Βίντεο")
     }
    }
    if(recordingMessage.isNotBlank()) Text(recordingMessage,style=MaterialTheme.typography.bodySmall,color=if(recordingMessage.startsWith("Αποτυχία"))MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.secondary)
   }
   if(camera.protocol=="ONVIF" && camera.address.isNotBlank()) {
    var motionCheckMessage by remember(camera.id){mutableStateOf("")}
    var checkingMotion by remember(camera.id){mutableStateOf(false)}
    var monitoringMotion by remember(camera.id){mutableStateOf(false)}
    var motionMonitorMessage by remember(camera.id){mutableStateOf("Η παρακολούθηση είναι απενεργοποιημένη.")}
    var motionMonitorJob by remember(camera.id){mutableStateOf<Job?>(null)}
    val notificationPermissionLauncher = rememberLauncherForActivityResult(
     ActivityResultContracts.RequestPermission()
    ) { granted ->
     if(granted) {
      runCatching { startMotionMonitoring(appContext,camera) }
       .onSuccess { monitoringMotion=true; motionMonitorMessage="Παρακολούθηση στο παρασκήνιο ενεργοποιήθηκε." }
       .onFailure { motionMonitorMessage="Αποτυχία εκκίνησης: ${it.message}" }
     }
    }
        OutlinedButton(
     onClick={
      if(monitoringMotion) {
       stopMotionMonitoring(appContext,camera.id)
       monitoringMotion=false
       motionMonitorMessage="Η παρακολούθηση σταμάτησε."
      } else if(Build.VERSION.SDK_INT>=33 &&
       appContext.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)!=PackageManager.PERMISSION_GRANTED) {
       notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
      } else {
       runCatching { startMotionMonitoring(appContext,camera) }
        .onSuccess { monitoringMotion=true; motionMonitorMessage="Παρακολούθηση στο παρασκήνιο ενεργοποιήθηκε." }
        .onFailure { motionMonitorMessage="Αποτυχία εκκίνησης: ${it.message}" }
      }
     },
     enabled=!checkingMotion,
     modifier=Modifier.fillMaxWidth()
    ) {
     Icon(if(monitoringMotion) Icons.Default.Stop else Icons.Default.NotificationsActive,null)
     Spacer(Modifier.width(8.dp))
     Text(if(monitoringMotion) "Διακοπή παρακολούθησης" else "Έναρξη ειδοποιήσεων κίνησης")
    }
    Text(motionMonitorMessage,style=MaterialTheme.typography.bodySmall)
    OutlinedButton(
     onClick={
      checkingMotion=true
      motionCheckMessage="Έλεγχος ONVIF Events…"
      exportScope.launch {
       motionCheckMessage=runCatching { checkOnvifMotionSupport(camera) }
        .getOrElse { "Αποτυχία ελέγχου συμβάντων: ${it.message ?: "Άγνωστο σφάλμα"}" }
       checkingMotion=false
      }
     },
     enabled=!checkingMotion,
     modifier=Modifier.fillMaxWidth()
    ) {
     if(checkingMotion) CircularProgressIndicator(Modifier.size(18.dp),strokeWidth=2.dp)
     else Icon(Icons.Default.Sensors,null)
     Spacer(Modifier.width(8.dp))
     Text(if(checkingMotion) "Έλεγχος…" else "Έλεγχος υποστήριξης κίνησης")
    }
    if(motionCheckMessage.isNotBlank()) Text(motionCheckMessage,style=MaterialTheme.typography.bodySmall)

    var ptzMessage by remember(camera.id){mutableStateOf("Έλεγχος PTZ μέσω ONVIF")}
    val ptzScope= rememberCoroutineScope()
    fun move(pan:Float,tilt:Float,zoom:Float=0f,stop:Boolean=false) {
     ptzScope.launch {
      ptzMessage="Αποστολή εντολής PTZ…"
      try { sendOnvifPtz(camera,pan,tilt,zoom,stop);ptzMessage=if(stop)"Η κίνηση σταμάτησε." else "Η εντολή PTZ στάλθηκε." }
      catch(e:Exception) { ptzMessage="PTZ: "+(e.message?:"Αποτυχία εντολής") }
     }
    }
    Card(Modifier.fillMaxWidth()) {
     Column(Modifier.fillMaxWidth().padding(12.dp),horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement=Arrangement.spacedBy(6.dp)) {
      Text("Χειρισμός κάμερας (PTZ)",fontWeight=FontWeight.SemiBold)
      Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
       OutlinedButton(onClick={move(-0.7f,0.7f)}){Text("↖")}
       OutlinedButton(onClick={move(0f,1f)}){Icon(Icons.Default.KeyboardArrowUp,"Πάνω")}
       OutlinedButton(onClick={move(0.7f,0.7f)}){Text("↗")}
      }
      Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
       OutlinedButton(onClick={move(-1f,0f)}){Icon(Icons.Default.KeyboardArrowLeft,"Αριστερά")}
       OutlinedButton(onClick={move(0f,0f,stop=true)}){Icon(Icons.Default.Stop,"Stop")}
       OutlinedButton(onClick={move(1f,0f)}){Icon(Icons.Default.KeyboardArrowRight,"Δεξιά")}
      }
      Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
       OutlinedButton(onClick={move(-0.7f,-0.7f)}){Text("↙")}
       OutlinedButton(onClick={move(0f,-1f)}){Icon(Icons.Default.KeyboardArrowDown,"Κάτω")}
       OutlinedButton(onClick={move(0.7f,-0.7f)}){Text("↘")}
      }
      Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
       OutlinedButton(onClick={move(0f,0f,1f)}){Text("Zoom +")}
       OutlinedButton(onClick={move(0f,0f,-1f)}){Text("Zoom −")}
      }
      Text(ptzMessage,style=MaterialTheme.typography.bodySmall)
     }
    }
   }
  }
  if(error.isNotBlank())Text("Σφάλμα: $error",color=MaterialTheme.colorScheme.error)
  Text("Υποστηριζόμενες ροές: RTSP, HTTP/HTTPS, HLS και DASH. RTMP, MJPEG και κλειστά πρωτόκολλα κατασκευαστών δεν υποστηρίζονται ακόμη.",style=MaterialTheme.typography.bodySmall)
 }

  if(showRecordings) AlertDialog(
   onDismissRequest={showRecordings=false},
   title={Text("Αποθηκευμένα βίντεο")},
   text={
    if(recordings.isEmpty()) Text("Δεν υπάρχουν ακόμη εγγραφές.")
    else LazyColumn(verticalArrangement=Arrangement.spacedBy(6.dp),modifier=Modifier.heightIn(max=360.dp)) {
     items(recordings,key={it.absolutePath}) { file ->
      Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
       Column(Modifier.weight(1f)) {
        Text(file.name,style=MaterialTheme.typography.bodyMedium)
        Text("${String.format("%.1f",file.length()/1048576.0)} MB",style=MaterialTheme.typography.labelSmall)
       }
       IconButton(onClick={
        val marker=File(file.absolutePath+".keep")
        if(marker.exists()) marker.delete() else marker.writeText("protected")
        recordingMessage=if(marker.exists())"Η εγγραφή προστατεύτηκε." else "Η προστασία αφαιρέθηκε."
       }) { Icon(if(File(file.absolutePath+".keep").exists()) Icons.Default.Lock else Icons.Default.LockOpen,"Προστασία εγγραφής") }
       IconButton(onClick={playbackFile=file;showRecordings=false}) { Icon(Icons.Default.PlayArrow,"Αναπαραγωγή") }
       IconButton(onClick={if(file.delete()){File(file.absolutePath+".keep").delete();recordings=recordings.filterNot{it==file}} else recordingMessage="Δεν ήταν δυνατή η διαγραφή του αρχείου."}) { Icon(Icons.Default.Delete,"Διαγραφή") }
      }
     }
    }
   },
   confirmButton={
    Row(horizontalArrangement=Arrangement.spacedBy(4.dp)) {
     if (!snapshotFolder.isNullOrBlank()) {
      TextButton(onClick={
       val filesToExport = recordings.toList()
       showRecordings = false
       exportScope.launch {
        val result = withContext(Dispatchers.IO) {
         runCatching {
          filesToExport.forEach { exportRecordingToFolder(appContext, it, snapshotFolder) }
          "Αντιγράφηκαν ${filesToExport.size} εγγραφές στον επιλεγμένο φάκελο."
         }.getOrElse { "Αποτυχία εξαγωγής εγγραφών: ${it.message}" }
        }
        recordingMessage = result
       }
      }, enabled=recordings.isNotEmpty()) { Text("Εξαγωγή όλων") }
     }
     TextButton(onClick={showRecordings=false}){Text("Κλείσιμο")}
    }
   }
  )
  playbackFile?.let { file -> RecordingPlaybackDialog(file,onDismiss={playbackFile=null}) }
}


@Composable private fun RecordingPlaybackDialog(file: File, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val player = remember(file.absolutePath) {
        ExoPlayer.Builder(context).build().apply {
            setMediaItem(MediaItem.fromUri(Uri.fromFile(file)))
            prepare()
            playWhenReady = true
        }
    }
    DisposableEffect(player) { onDispose { player.release() } }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(file.name) },
        text = {
            AndroidView(
                factory = { ctx -> PlayerView(ctx).apply { this.player = player; useController = true } },
                update = { it.player = player },
                modifier = Modifier.fillMaxWidth().aspectRatio(16f / 9f)
            )
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Κλείσιμο") } }
    )
}

private fun captureCameraFrame(context:Context,surface:SurfaceView?,treeUri:String?){
 if(surface==null){Toast.makeText(context,"Δεν υπάρχει εικόνα για αποθήκευση.",Toast.LENGTH_SHORT).show();return}
 val bitmap=Bitmap.createBitmap(surface.width.coerceAtLeast(1),surface.height.coerceAtLeast(1),Bitmap.Config.ARGB_8888)
 val thread=HandlerThread("camera-snapshot").apply{start()}
 PixelCopy.request(surface,bitmap,{result->
  try{
   if(result==PixelCopy.SUCCESS){
    val fileName="MY-CAMERAS-${System.currentTimeMillis()}.jpg"
    if(!treeUri.isNullOrBlank()){
     val folder=DocumentFile.fromTreeUri(context,Uri.parse(treeUri)) ?: error("Invalid storage folder")
     val target=folder.createFile("image/jpeg",fileName) ?: error("Could not create image file")
     context.contentResolver.openOutputStream(target.uri)?.use{bitmap.compress(Bitmap.CompressFormat.JPEG,92,it)} ?: error("Could not open storage folder")
    }else{
     val dir=context.getExternalFilesDir(Environment.DIRECTORY_PICTURES)?:context.filesDir
     if(!dir.exists())dir.mkdirs()
     java.io.File(dir,fileName).outputStream().use{bitmap.compress(Bitmap.CompressFormat.JPEG,92,it)}
    }
    Toast.makeText(context,"Το στιγμιότυπο αποθηκεύτηκε: $fileName",Toast.LENGTH_LONG).show()
   }else Toast.makeText(context,"Δεν ήταν δυνατή η λήψη εικόνας (κωδικός $result).",Toast.LENGTH_LONG).show()
  }catch(e:Exception){Toast.makeText(context,"Αποτυχία αποθήκευσης: ${e.message}",Toast.LENGTH_LONG).show()}
  finally{bitmap.recycle();thread.quitSafely()}
 },Handler(thread.looper))
}

@Composable private fun AddCameraDialog(initial:CameraEntry?=null,onDismiss:()->Unit,onSave:(CameraEntry)->Unit){
 var name by remember(initial?.id){mutableStateOf(initial?.name?: "")};var host by remember(initial?.id){mutableStateOf(initial?.host?: "")};var port by remember(initial?.id){mutableStateOf(initial?.port?: "554")}
 var stream by remember(initial?.id){mutableStateOf(initial?.streamUrl?: "")};var user by remember(initial?.id){mutableStateOf(initial?.username?: "")};var pass by remember(initial?.id){mutableStateOf(initial?.password?: "")}
 val scope=rememberCoroutineScope(); var resolving by remember{mutableStateOf(false)}; var resolveMessage by remember{mutableStateOf("")}
 AlertDialog(onDismissRequest=onDismiss,title={Text(if(initial==null)"Προσθήκη κάμερας" else "Επεξεργασία κάμερας")},text={Column(verticalArrangement=Arrangement.spacedBy(7.dp)){
  OutlinedTextField(name,{name=it},label={Text("Όνομα κάμερας")},singleLine=true)
  OutlinedTextField(host,{host=it},label={Text("IP ή όνομα συσκευής")},singleLine=true)
  OutlinedTextField(port,{port=it},label={Text("Θύρα RTSP")},singleLine=true,keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Number))
  OutlinedTextField(stream,{stream=it},label={Text("Διεύθυνση ροής (RTSP / HTTP / HLS / DASH)")},placeholder={Text("rtsp://… ή https://…/stream.m3u8")},singleLine=true)
  OutlinedTextField(user,{user=it},label={Text("Όνομα χρήστη (αν υπάρχει)")},singleLine=true)
  OutlinedTextField(pass,{pass=it},label={Text("Κωδικός (αν υπάρχει)")},singleLine=true,visualTransformation=PasswordVisualTransformation())
  if(initial?.protocol=="ONVIF" && initial.address.isNotBlank()) {
   OutlinedButton(onClick={
    resolving=true; resolveMessage="Ανάκτηση RTSP από την κάμερα…"
    scope.launch {
     try { stream=resolveOnvifStream(initial.copy(username=user.trim(),password=pass)); resolveMessage="Βρέθηκε RTSP stream. Πάτησε Αποθήκευση." }
     catch(e:Exception) { resolveMessage="ONVIF: "+(e.message ?: "Αποτυχία") }
     finally { resolving=false }
    }
   },enabled=!resolving,modifier=Modifier.fillMaxWidth()) {
    if(resolving) CircularProgressIndicator(Modifier.size(18.dp),strokeWidth=2.dp) else Icon(Icons.Default.Link,null)
    Spacer(Modifier.width(8.dp)); Text("Αυτόματη λήψη RTSP (ONVIF)")
   }
   if(resolveMessage.isNotBlank()) Text(resolveMessage,style=MaterialTheme.typography.bodySmall)
  }
  Text("Για ONVIF απαιτούνται έγκυρα στοιχεία σύνδεσης κάμερας.",style=MaterialTheme.typography.bodySmall)
 }},confirmButton={TextButton(enabled=name.isNotBlank()&&host.isNotBlank(),onClick={onSave(CameraEntry(id=initial?.id?:UUID.randomUUID().toString(),name=name.trim(),host=host.trim(),port=port.trim(),protocol=initial?.protocol?:"RTSP",address=initial?.address?:"",streamUrl=stream.trim(),username=user.trim(),password=pass))}){Text("Αποθήκευση")}},dismissButton={TextButton(onClick=onDismiss){Text("Άκυρο")}})
}


private fun xmlEscape(value: String): String = value
    .replace("&", "&amp;")
    .replace("<", "&lt;")
    .replace(">", "&gt;")
    .replace("\"", "&quot;")
    .replace("'", "&apos;")

private fun xmlUnescape(value: String): String = value
    .replace("&lt;", "<")
    .replace("&gt;", ">")
    .replace("&quot;", "\"")
    .replace("&apos;", "'")
    .replace("&amp;", "&")

private fun selectOnvifProfileToken(profilesXml: String, preferPtz: Boolean = false): String {
    val profilePattern = Regex(
        "<(?:\\w+:)?Profiles\\b([^>]*)>(.*?)</(?:\\w+:)?Profiles>",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
    )
    val matches = profilePattern.findAll(profilesXml).toList()
    val selected = if (preferPtz) {
        matches.firstOrNull { it.groupValues[2].contains("PTZConfiguration", ignoreCase = true) }
            ?: matches.firstOrNull()
    } else {
        matches.firstOrNull()
    }
    val attributes = selected?.groupValues?.get(1) ?: error("Δεν βρέθηκε ONVIF profile.")
    return Regex("""token=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
        .find(attributes)?.groupValues?.get(1)
        ?: error("Το ONVIF profile δεν περιέχει token.")
}

private fun onvifSecurityHeader(camera: CameraEntry): String {
    if (camera.username.isBlank()) return ""
    val nonce = ByteArray(16).also { SecureRandom().nextBytes(it) }
    val created = java.time.Instant.now().toString()
    val digestInput = nonce + created.toByteArray(Charsets.UTF_8) + camera.password.toByteArray(Charsets.UTF_8)
    val digest = java.security.MessageDigest.getInstance("SHA-1").digest(digestInput)
    val nonceBase64 = Base64.encodeToString(nonce, Base64.NO_WRAP)
    val digestBase64 = Base64.encodeToString(digest, Base64.NO_WRAP)
    return """
        <s:Header>
          <wsse:Security s:mustUnderstand="1"
            xmlns:wsse="http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-wssecurity-secext-1.0.xsd"
            xmlns:wsu="http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-wssecurity-utility-1.0.xsd">
            <wsse:UsernameToken>
              <wsse:Username>${xmlEscape(camera.username)}</wsse:Username>
              <wsse:Password Type="http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-username-token-profile-1.0#PasswordDigest">${digestBase64}</wsse:Password>
              <wsse:Nonce EncodingType="http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-soap-message-security-1.0#Base64Binary">${nonceBase64}</wsse:Nonce>
              <wsu:Created>${created}</wsu:Created>
            </wsse:UsernameToken>
          </wsse:Security>
        </s:Header>
    """.trimIndent()
}

private suspend fun resolveOnvifStream(camera:CameraEntry):String = withContext(Dispatchers.IO) {
 val endpoint=camera.address.trim()
 require(endpoint.startsWith("http://") || endpoint.startsWith("https://")) { "Δεν υπάρχει έγκυρο ONVIF service URL." }
 fun request(url:String, action:String, body:String):String {
  val envelope="<?xml version=\"1.0\" encoding=\"UTF-8\"?><s:Envelope xmlns:s=\"http://www.w3.org/2003/05/soap-envelope\" xmlns:tds=\"http://www.onvif.org/ver10/device/wsdl\" xmlns:trt=\"http://www.onvif.org/ver10/media/wsdl\" xmlns:tt=\"http://www.onvif.org/ver10/schema\">"+onvifSecurityHeader(camera)+"<s:Body>"+body+"</s:Body></s:Envelope>"
  val c=java.net.URL(url).openConnection() as java.net.HttpURLConnection
  try {
   c.requestMethod="POST"; c.connectTimeout=5000; c.readTimeout=7000; c.doOutput=true
   c.setRequestProperty("Content-Type","application/soap+xml; charset=utf-8; action=\""+action+"\"")
   if(camera.username.isNotBlank()){val auth=Base64.encodeToString((camera.username+":"+camera.password).toByteArray(Charsets.UTF_8),Base64.NO_WRAP);c.setRequestProperty("Authorization","Basic "+auth)}
   c.outputStream.use{it.write(envelope.toByteArray(Charsets.UTF_8))}
   val code=c.responseCode
   val stream=if(code in 200..299)c.inputStream else c.errorStream
   val response=stream?.bufferedReader()?.use{it.readText()}.orEmpty()
   check(code in 200..299){"ONVIF HTTP "+code+": "+response.take(200)}
   return response
  } finally { c.disconnect() }
 }
 val caps=request(endpoint,"http://www.onvif.org/ver10/device/wsdl/GetCapabilities","<tds:GetCapabilities><tds:Category>Media</tds:Category></tds:GetCapabilities>")
 val media=Regex("<(?:\\w+:)?XAddr[^>]*>(.*?)</(?:\\w+:)?XAddr>",RegexOption.IGNORE_CASE).find(caps)?.groupValues?.get(1)?.trim()?.let(::xmlUnescape) ?: error("Δεν βρέθηκε Media service.")
 val profiles=request(media,"http://www.onvif.org/ver10/media/wsdl/GetProfiles","<trt:GetProfiles/>")
 val token=selectOnvifProfileToken(profiles)
 val stream=request(media,"http://www.onvif.org/ver10/media/wsdl/GetStreamUri","<trt:GetStreamUri><trt:StreamSetup><tt:Stream>RTP-Unicast</tt:Stream><tt:Transport><tt:Protocol>RTSP</tt:Protocol></tt:Transport></trt:StreamSetup><trt:ProfileToken>"+xmlEscape(token)+"</trt:ProfileToken></trt:GetStreamUri>")
 Regex("<(?:\\w+:)?Uri[^>]*>(.*?)</(?:\\w+:)?Uri>",RegexOption.IGNORE_CASE).find(stream)?.groupValues?.get(1)?.trim()?.let(::xmlUnescape) ?: error("Δεν επιστράφηκε RTSP URI.")
}


private suspend fun sendOnvifPtz(camera:CameraEntry, pan:Float, tilt:Float, zoom:Float=0f, stop:Boolean=false) = withContext(Dispatchers.IO) {
 val endpoint=camera.address.trim()
 require(endpoint.startsWith("http://") || endpoint.startsWith("https://")) { "Δεν υπάρχει ONVIF service URL." }
 fun soap(url:String, action:String, body:String):String {
  val envelope="<?xml version=\"1.0\" encoding=\"UTF-8\"?><s:Envelope xmlns:s=\"http://www.w3.org/2003/05/soap-envelope\" xmlns:tds=\"http://www.onvif.org/ver10/device/wsdl\" xmlns:trt=\"http://www.onvif.org/ver10/media/wsdl\" xmlns:tptz=\"http://www.onvif.org/ver20/ptz/wsdl\" xmlns:tt=\"http://www.onvif.org/ver10/schema\">"+onvifSecurityHeader(camera)+"<s:Body>"+body+"</s:Body></s:Envelope>"
  val connection=java.net.URL(url).openConnection() as java.net.HttpURLConnection
  try {
   connection.requestMethod="POST";connection.connectTimeout=5000;connection.readTimeout=7000;connection.doOutput=true
   connection.setRequestProperty("Content-Type","application/soap+xml; charset=utf-8; action=\"$action\"")
   if(camera.username.isNotBlank()) {
    val credentials=Base64.encodeToString((camera.username+":"+camera.password).toByteArray(Charsets.UTF_8),Base64.NO_WRAP)
    connection.setRequestProperty("Authorization","Basic $credentials")
   }
   connection.outputStream.use{it.write(envelope.toByteArray(Charsets.UTF_8))}
   val code=connection.responseCode
   val response=(if(code in 200..299)connection.inputStream else connection.errorStream)?.bufferedReader()?.use{it.readText()}.orEmpty()
   check(code in 200..299){"ONVIF HTTP $code: "+response.take(180)}
   return response
  } finally { connection.disconnect() }
 }
 val capabilities=soap(endpoint,"http://www.onvif.org/ver10/device/wsdl/GetCapabilities","<tds:GetCapabilities><tds:Category>All</tds:Category></tds:GetCapabilities>")
 val ptzBlock=Regex("<(?:\\w+:)?PTZ\\b[^>]*>(.*?)</(?:\\w+:)?PTZ>",setOf(RegexOption.IGNORE_CASE,RegexOption.DOT_MATCHES_ALL)).find(capabilities)?.groupValues?.get(1)
  ?: error("Η κάμερα δεν δηλώνει υπηρεσία PTZ.")
 val ptzUrl=Regex("<(?:\\w+:)?XAddr[^>]*>(.*?)</(?:\\w+:)?XAddr>",RegexOption.IGNORE_CASE).find(ptzBlock)?.groupValues?.get(1)?.trim()?.let(::xmlUnescape)
  ?: error("Δεν βρέθηκε διεύθυνση PTZ.")
 val mediaBlock=Regex("<(?:\\w+:)?Media\\b[^>]*>(.*?)</(?:\\w+:)?Media>",setOf(RegexOption.IGNORE_CASE,RegexOption.DOT_MATCHES_ALL)).find(capabilities)?.groupValues?.get(1)
  ?: error("Δεν βρέθηκε υπηρεσία Media.")
 val mediaUrl=Regex("<(?:\\w+:)?XAddr[^>]*>(.*?)</(?:\\w+:)?XAddr>",RegexOption.IGNORE_CASE).find(mediaBlock)?.groupValues?.get(1)?.trim()?.let(::xmlUnescape)
  ?: error("Δεν βρέθηκε διεύθυνση Media.")
 val profiles=soap(mediaUrl,"http://www.onvif.org/ver10/media/wsdl/GetProfiles","<trt:GetProfiles/>")
 val token=selectOnvifProfileToken(profiles, preferPtz = true)
 if(stop) {
  soap(ptzUrl,"http://www.onvif.org/ver20/ptz/wsdl/Stop","<tptz:Stop><tptz:ProfileToken>${xmlEscape(token)}</tptz:ProfileToken><tptz:PanTilt>true</tptz:PanTilt><tptz:Zoom>true</tptz:Zoom></tptz:Stop>")
 } else {
  val body="<tptz:ContinuousMove><tptz:ProfileToken>${xmlEscape(token)}</tptz:ProfileToken><tptz:Velocity><tt:PanTilt x=\"$pan\" y=\"$tilt\"/><tt:Zoom x=\"$zoom\"/></tptz:Velocity><tptz:Timeout>PT2S</tptz:Timeout></tptz:ContinuousMove>"
  soap(ptzUrl,"http://www.onvif.org/ver20/ptz/wsdl/ContinuousMove",body)
 }
}

private suspend fun discoverOnvif(context:Context):List<CameraEntry> = withContext(Dispatchers.IO){
 val found=linkedMapOf<String,CameraEntry>();val wifi=context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
 val lock=wifi.createMulticastLock("mycameras-wsd").apply{setReferenceCounted(false);acquire()}
 try{
  val xml="""<?xml version="1.0" encoding="UTF-8"?><e:Envelope xmlns:e="http://www.w3.org/2003/05/soap-envelope" xmlns:w="http://schemas.xmlsoap.org/ws/2004/08/addressing" xmlns:d="http://schemas.xmlsoap.org/ws/2005/04/discovery" xmlns:dn="http://www.onvif.org/ver10/network/wsdl"><e:Header><w:MessageID>urn:uuid:${UUID.randomUUID()}</w:MessageID><w:To>urn:schemas-xmlsoap-org:ws:2005:04:discovery</w:To><w:Action>http://schemas.xmlsoap.org/ws/2005/04/discovery/Probe</w:Action></e:Header><e:Body><d:Probe><d:Types>dn:NetworkVideoTransmitter</d:Types></d:Probe></e:Body></e:Envelope>""".toByteArray(Charsets.UTF_8)
  DatagramSocket(null).use{s->s.reuseAddress=true;s.soTimeout=700;s.bind(InetSocketAddress(0));s.send(DatagramPacket(xml,xml.size,InetAddress.getByName("239.255.255.250"),3702));val end=System.currentTimeMillis()+5000
   while(System.currentTimeMillis()<end){try{val b=ByteArray(16000);val p=DatagramPacket(b,b.size);s.receive(p);val body=String(p.data,p.offset,p.length,Charsets.UTF_8);val x=Regex("<(?:\\w+:)?XAddrs[^>]*>(.*?)</(?:\\w+:)?XAddrs>",RegexOption.IGNORE_CASE).find(body)?.groupValues?.get(1)?.trim()?.split(Regex("\\s+"))?.firstOrNull()?.let(::xmlUnescape).orEmpty();val ip=p.address.hostAddress;val scope=Regex("<(?:\\w+:)?Scopes[^>]*>(.*?)</(?:\\w+:)?Scopes>",RegexOption.IGNORE_CASE).find(body)?.groupValues?.get(1)?.substringAfterLast("/")?.take(40)?.takeIf{it.isNotBlank()}?:"Κάμερα ONVIF";found[ip]=CameraEntry(name=scope,host=ip,port="554",protocol="ONVIF",address=x)}catch(_:SocketTimeoutException){}}
  }
 }catch(_:Exception){}finally{runCatching{if(lock.isHeld)lock.release()}}
 found.values.toList()
}
private fun loadCameras(raw:String):List<CameraEntry> = try{val a=JSONArray(raw);(0 until a.length()).map{val o=a.getJSONObject(it);CameraEntry(id=o.optString("id",UUID.randomUUID().toString()),name=o.optString("name"),host=o.optString("host"),port=o.optString("port","554"),protocol=o.optString("protocol","RTSP"),address=o.optString("address",""),streamUrl=o.optString("streamUrl",""),username=o.optString("username",""),password=o.optString("password",""))}}catch(_:Exception){emptyList()}
private fun saveCameras(list:List<CameraEntry>):String{val a=JSONArray();list.forEach{a.put(JSONObject().put("id",it.id).put("name",it.name).put("host",it.host).put("port",it.port).put("protocol",it.protocol).put("address",it.address).put("streamUrl",it.streamUrl).put("username",it.username).put("password",it.password))};return a.toString()}
