package com.mycameras.app

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items as gridItems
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
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.util.UUID

private data class CameraEntry(val name:String,val host:String,val port:String,val protocol:String,val address:String="")
class MainActivity:ComponentActivity(){ override fun onCreate(savedInstanceState:Bundle?){super.onCreate(savedInstanceState);setContent{MyCamerasApp(this)}} }

@OptIn(ExperimentalMaterial3Api::class)
@Composable private fun MyCamerasApp(context:Context){
 val prefs=remember{context.getSharedPreferences("my_cameras",Context.MODE_PRIVATE)}
 var dark by remember{mutableStateOf(prefs.getBoolean("dark",true))}; var grid by remember{mutableStateOf(prefs.getBoolean("grid",true))}
 var tab by remember{mutableIntStateOf(0)}; var showAdd by remember{mutableStateOf(false)}
 var cameras by remember{mutableStateOf(loadCameras(prefs.getString("cameras","[]")?:"[]"))}
 var discovered by remember{mutableStateOf<List<CameraEntry>>(emptyList())}; var scanning by remember{mutableStateOf(false)}
 var message by remember{mutableStateOf("Αναζήτησε συμβατές κάμερες στο Wi-Fi σου.")}; val scope= rememberCoroutineScope()
 MaterialTheme(colorScheme=if(dark) darkColorScheme() else lightColorScheme()){
  Scaffold(topBar={TopAppBar(title={Column{Text("MY CAMERAS",fontWeight=FontWeight.Bold);Text("Ενιαίος έλεγχος καμερών",style=MaterialTheme.typography.labelSmall)}},actions={IconButton(onClick={grid=!grid;prefs.edit().putBoolean("grid",grid).apply()}){Icon(if(grid)Icons.Default.List else Icons.Default.GridView,"Αλλαγή προβολής")}})},
   bottomBar={NavigationBar{NavigationBarItem(tab==0,{tab=0},{Icon(Icons.Default.CameraAlt,null)},label={Text("Κάμερες")});NavigationBarItem(tab==1,{tab=1},{Icon(Icons.Default.Settings,null)},label={Text("Ρυθμίσεις")})}},
   floatingActionButton={if(tab==0)FloatingActionButton(onClick={showAdd=true}){Icon(Icons.Default.Add,"Προσθήκη")}}){pad->
    if(tab==0) Column(Modifier.padding(pad).fillMaxSize().padding(16.dp)){
     Text("Οι κάμερές μου",style=MaterialTheme.typography.headlineSmall,fontWeight=FontWeight.Bold)
     Text("Αναζήτηση ONVIF και χειροκίνητη προσθήκη.",style=MaterialTheme.typography.bodyMedium)
     Spacer(Modifier.height(12.dp))
     Button(onClick={scanning=true;message="Αναζήτηση ONVIF στο τοπικό Wi-Fi…";scope.launch{val r=withContext(Dispatchers.IO){discoverOnvif(context)};discovered=r;scanning=false;message=if(r.isEmpty())"Δεν βρέθηκαν συσκευές ONVIF. Δοκίμασε χειροκίνητη προσθήκη." else "Βρέθηκαν ${r.size} συσκευές ONVIF."}},enabled=!scanning,modifier=Modifier.fillMaxWidth()) {if(scanning)CircularProgressIndicator(Modifier.size(18.dp),strokeWidth=2.dp) else Icon(Icons.Default.Search,null);Spacer(Modifier.width(8.dp));Text(if(scanning)"Αναζήτηση…" else "Αναζήτηση καμερών στο Wi-Fi")}
     Text(message,style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.secondary,modifier=Modifier.padding(vertical=8.dp))
     if(discovered.isNotEmpty()){Text("Συσκευές που εντοπίστηκαν",fontWeight=FontWeight.SemiBold);discovered.forEach{d->Card(Modifier.fillMaxWidth().padding(vertical=3.dp)){Row(Modifier.padding(10.dp),verticalAlignment=Alignment.CenterVertically){Icon(Icons.Default.CameraAlt,null);Spacer(Modifier.width(8.dp));Column(Modifier.weight(1f)){Text(d.name,fontWeight=FontWeight.SemiBold);Text(d.host,style=MaterialTheme.typography.bodySmall);if(d.address.isNotBlank())Text(d.address,style=MaterialTheme.typography.labelSmall,maxLines=2)};TextButton(onClick={if(cameras.none{it.host==d.host}){cameras=cameras+d;prefs.edit().putString("cameras",saveCameras(cameras)).apply()}}){Text("Προσθήκη")}}}}}
     Spacer(Modifier.height(8.dp));Row(verticalAlignment=Alignment.CenterVertically){Text("Αποθηκευμένες κάμερες",fontWeight=FontWeight.SemiBold,modifier=Modifier.weight(1f));Text(if(grid)"Πλέγμα" else "Λίστα",style=MaterialTheme.typography.labelSmall)}
     if(cameras.isEmpty()) Card(shape=RoundedCornerShape(18.dp),modifier=Modifier.fillMaxWidth().padding(top=8.dp)){Column(Modifier.padding(20.dp),horizontalAlignment=Alignment.CenterHorizontally){Icon(Icons.Default.CameraAlt,null,modifier=Modifier.size(38.dp));Text("Δεν έχεις προσθέσει κάμερες",fontWeight=FontWeight.SemiBold);Text("Η αναζήτηση εντοπίζει μόνο συσκευές που απαντούν στο ONVIF. Δεν εντοπίζονται όλες οι Wi-Fi κάμερες.",style=MaterialTheme.typography.bodySmall);OutlinedButton(onClick={showAdd=true}){Text("Χειροκίνητη προσθήκη")}}}
     else if(grid) LazyVerticalGrid(columns=GridCells.Fixed(2),verticalArrangement=Arrangement.spacedBy(8.dp),horizontalArrangement=Arrangement.spacedBy(8.dp)){gridItems(cameras){c->Card(Modifier.fillMaxWidth()){Column(Modifier.padding(12.dp)){Icon(Icons.Default.Videocam,null);Text(c.name,fontWeight=FontWeight.SemiBold);Text("${c.host}:${c.port}",style=MaterialTheme.typography.bodySmall);Text(c.protocol,style=MaterialTheme.typography.labelSmall);Text("Δεν έχει συνδεθεί ακόμη",style=MaterialTheme.typography.labelSmall);TextButton(onClick={cameras=cameras-c;prefs.edit().putString("cameras",saveCameras(cameras)).apply()}){Icon(Icons.Default.Delete,null);Text("Διαγραφή")}}}}}
     else LazyColumn(verticalArrangement=Arrangement.spacedBy(8.dp)){items(cameras){c->Card(Modifier.fillMaxWidth()){Row(Modifier.padding(12.dp),verticalAlignment=Alignment.CenterVertically){Icon(Icons.Default.Videocam,null);Spacer(Modifier.width(10.dp));Column(Modifier.weight(1f)){Text(c.name,fontWeight=FontWeight.SemiBold);Text("${c.host}:${c.port} · ${c.protocol}",style=MaterialTheme.typography.bodySmall);Text("Αποθηκευμένη · η ζωντανή εικόνα δεν είναι ακόμη ενεργή",style=MaterialTheme.typography.labelSmall)};IconButton(onClick={cameras=cameras-c;prefs.edit().putString("cameras",saveCameras(cameras)).apply()}){Icon(Icons.Default.Delete,"Διαγραφή")}}}}}
    }else Column(Modifier.padding(pad).fillMaxSize().padding(16.dp)){Text("Ρυθμίσεις",style=MaterialTheme.typography.headlineSmall,fontWeight=FontWeight.Bold);Card{Row(Modifier.fillMaxWidth().padding(16.dp),verticalAlignment=Alignment.CenterVertically){Column(Modifier.weight(1f)){Text("Εμφάνιση",fontWeight=FontWeight.SemiBold);Text(if(dark)"Σκούρο θέμα" else "Ανοιχτό θέμα",style=MaterialTheme.typography.bodySmall)};Switch(dark,{dark=it;prefs.edit().putBoolean("dark",it).apply()})}};Spacer(Modifier.height(12.dp));Text("MY CAMERAS · 0.2.0",style=MaterialTheme.typography.bodySmall);Text("Αυτή η έκδοση περιλαμβάνει αναζήτηση ONVIF. Η ζωντανή εικόνα, PTZ, ήχος και απομακρυσμένη πρόσβαση θα προστεθούν σε επόμενα στάδια.",style=MaterialTheme.typography.bodySmall)}
  }
  if(showAdd)AddCameraDialog({showAdd=false}){c->cameras=cameras+c;prefs.edit().putString("cameras",saveCameras(cameras)).apply();showAdd=false}
 }
}

@Composable private fun AddCameraDialog(onDismiss:()->Unit,onSave:(CameraEntry)->Unit){var name by remember{mutableStateOf("")};var host by remember{mutableStateOf("")};var port by remember{mutableStateOf("554")};var protocol by remember{mutableStateOf("RTSP")};AlertDialog(onDismissRequest=onDismiss,title={Text("Χειροκίνητη προσθήκη")},text={Column(verticalArrangement=Arrangement.spacedBy(7.dp)){OutlinedTextField(name,{name=it},label={Text("Όνομα κάμερας")},singleLine=true);OutlinedTextField(host,{host=it},label={Text("IP ή διεύθυνση")},singleLine=true);OutlinedTextField(port,{port=it},label={Text("Θύρα")},singleLine=true,keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Number));Row{FilterChip(protocol=="RTSP",{protocol="RTSP"},label={Text("RTSP")});Spacer(Modifier.width(8.dp));FilterChip(protocol=="ONVIF",{protocol="ONVIF"},label={Text("ONVIF")})}}},confirmButton={TextButton(enabled=name.isNotBlank()&&host.isNotBlank()&&port.isNotBlank(),onClick={onSave(CameraEntry(name.trim(),host.trim(),port.trim(),protocol))}){Text("Αποθήκευση")}},dismissButton={TextButton(onClick=onDismiss){Text("Άκυρο")}})}

private suspend fun discoverOnvif(context:Context):List<CameraEntry> = withContext(Dispatchers.IO){
 val found=linkedMapOf<String,CameraEntry>();val wifi=context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
 val lock=wifi.createMulticastLock("mycameras-wsd").apply{setReferenceCounted(false);acquire()}
 try{
  val xml="""<?xml version="1.0" encoding="UTF-8"?><e:Envelope xmlns:e="http://www.w3.org/2003/05/soap-envelope" xmlns:w="http://schemas.xmlsoap.org/ws/2004/08/addressing" xmlns:d="http://schemas.xmlsoap.org/ws/2005/04/discovery" xmlns:dn="http://www.onvif.org/ver10/network/wsdl"><e:Header><w:MessageID>urn:uuid:${UUID.randomUUID()}</w:MessageID><w:To>urn:schemas-xmlsoap-org:ws:2005:04:discovery</w:To><w:Action>http://schemas.xmlsoap.org/ws/2005/04/discovery/Probe</w:Action></e:Header><e:Body><d:Probe><d:Types>dn:NetworkVideoTransmitter</d:Types></d:Probe></e:Body></e:Envelope>""".toByteArray(Charsets.UTF_8)
  DatagramSocket(null).use{s->s.reuseAddress=true;s.soTimeout=700;s.bind(InetSocketAddress(0));s.send(DatagramPacket(xml,xml.size,InetAddress.getByName("239.255.255.250"),3702));val end=System.currentTimeMillis()+5000
   while(System.currentTimeMillis()<end){try{val b=ByteArray(16000);val p=DatagramPacket(b,b.size);s.receive(p);val body=String(p.data,p.offset,p.length,Charsets.UTF_8);val x=Regex("<(?:\\w+:)?XAddrs[^>]*>(.*?)</(?:\\w+:)?XAddrs>",RegexOption.IGNORE_CASE).find(body)?.groupValues?.get(1)?.trim()?.split(Regex("\\s+"))?.firstOrNull().orEmpty();val ip=p.address.hostAddress;val scope=Regex("<(?:\\w+:)?Scopes[^>]*>(.*?)</(?:\\w+:)?Scopes>",RegexOption.IGNORE_CASE).find(body)?.groupValues?.get(1)?.substringAfterLast("/")?.take(40)?.takeIf{it.isNotBlank()}?:"Συσκευή ONVIF";found[ip]=CameraEntry(scope,ip,"80","ONVIF",x)}catch(_:SocketTimeoutException){}}
  }
 }catch(_:Exception){}finally{runCatching{if(lock.isHeld)lock.release()}}
 found.values.toList()
}
private fun loadCameras(raw:String):List<CameraEntry> = try{val a=JSONArray(raw);(0 until a.length()).map{val o=a.getJSONObject(it);CameraEntry(o.optString("name"),o.optString("host"),o.optString("port","554"),o.optString("protocol","RTSP"),o.optString("address",""))}}catch(_:Exception){emptyList()}
private fun saveCameras(list:List<CameraEntry>):String{val a=JSONArray();list.forEach{a.put(JSONObject().put("name",it.name).put("host",it.host).put("port",it.port).put("protocol",it.protocol).put("address",it.address))};return a.toString()}
