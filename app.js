const $ = selector => document.querySelector(selector);
const ua = navigator.userAgent;
const os = /Android/i.test(ua) ? 'android' : /Windows/.test(ua) ? 'win' : /Macintosh/.test(ua) && navigator.maxTouchPoints < 2 ? 'mac' : /Linux/.test(ua) && !/CrOS/.test(ua) ? 'linux' : '';
const platform = {mac:'Mac',win:'Windows',linux:'Linux',android:'Android'};
if(os){
  $('#primary').href = $('[data-os="'+os+'"]').href;
  $('#primary span').textContent = 'Download for '+platform[os];
}
const reduce=matchMedia('(prefers-reduced-motion: reduce)');
const devices=$('.devices');
$('header').onpointermove=e=>{
  if(reduce.matches||e.pointerType!=='mouse')return;
  devices.style.setProperty('--shift',(e.clientX/innerWidth-.5)*12+'px');
};
const descriptions=[
 ['Reply from your keyboard.','Your phone sends the text. Your computer gives you room to type. Try sending a sample reply to Maya.','Enable SMS access for texts and notification access for alerts.'],
 ['Send a photo back.','You edited a shot on your computer. Send it straight to Android so you can share it in the group chat.','Allow photo access for your gallery or All files access for the file browser.'],
 ['Copy here, paste there.','Move a meeting point to your phone without retyping the address. The shared clipboard works in both directions.','Automatic copying from Android uses the Accessibility service.'],
 ['Use your Android apps.','Take a closer look at the trail from your computer. The app runs on Android while your mouse controls the view.','Enable PhoneCast in Android Accessibility settings for mouse and keyboard control.']
];
const samples=[...document.querySelectorAll('.example')];
const switches=[...document.querySelectorAll('.switches button')];
switches.forEach((button,i)=>button.onclick=()=>{
 switches.forEach((el,j)=>{el.setAttribute('aria-pressed',String(j===i));samples[j].hidden=j!==i});
 const [head,text,note]=descriptions[i];
 $('#story').innerHTML='<h3>'+head+'</h3><p>'+text+'</p><small>'+note+'</small>';
 $('.canvas').dataset.index=i;
});
switches[0].click();
samples.forEach((panel,i)=>{
 const btn=panel.querySelector('button'), initial=btn.innerHTML;
 btn.onclick=()=>{
  const active=panel.classList.toggle('done');
  btn.innerHTML=active?['Sent ✓ · Reset','Sent to Pixel 9 ✓ · Reset','Copied ✓ · Reset','Zoom out'][i]:initial;
  if(i===0)$('.result').hidden=!active;
  if(i===2)$('.paste').textContent=active?'North trail parking lot':'Paste location here';
 };
});
