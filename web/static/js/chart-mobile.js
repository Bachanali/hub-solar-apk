/* 🔔 patch87/90 — Chart legends: portrait dropdown, landscape native.
   Orientation change par BINA refresh ke switch hota hai. */
(function(){
  if(!window.Chart) return;
  const portrait=()=>!!(window.matchMedia&&window.matchMedia("(orientation: portrait)").matches&&window.innerWidth<600);
  function swatch(c){ return c==="transparent"?"#888":(String(c||"#888").slice(0,7)); }

  function removeDropdown(chart){
    if(!chart.__mobileLegend) return;
    try{ chart.__mobileLegend.remove(); }catch(e){}
    chart.__mobileLegend=null; chart.__mobileLegendItems=null;
  }
  function addDropdown(chart){
    if(chart.__mobileLegend) return;
    const cv=chart.canvas; if(!cv||!cv.parentElement) return;
    const box=cv.parentElement;
    if(getComputedStyle(box).position==='static') box.style.position='relative';
    const ds=chart.data.datasets||[], labels=chart.data.labels||[];
    const items=ds.length>1
      ? ds.map((d,i)=>({label:d.label||("Series "+(i+1)),color:d.borderColor||d.backgroundColor,i,kind:"ds"}))
      : labels.length>1
        ? labels.map((l,i)=>({label:String(l),color:(ds[0]&&(ds[0].backgroundColor&&ds[0].backgroundColor[i]||ds[0].borderColor))||"#888",i,kind:"data"}))
        : [];
    if(!items.length) return;
    const det=document.createElement("details");
    det.className="chart-legend-dd";
    det.innerHTML="<summary>Legend ▾</summary><div class='chart-legend-body'></div>";
    const body=det.querySelector(".chart-legend-body");
    items.forEach(it=>{
      const row=document.createElement("label");
      const cb=document.createElement("input"); cb.type="checkbox"; cb.checked=!(it.kind==="ds"?ds[it.i].hidden:chart.getDataVisibility(it.i));
      const sp=document.createElement("span"); sp.className="chart-legend-sw"; sp.style.background=swatch(it.color);
      const tx=document.createElement("span"); tx.textContent=it.label;
      cb.addEventListener("change",()=>{
        if(it.kind==="ds") ds[it.i].hidden=!cb.checked;
        else chart.toggleDataVisibility(it.i);
        chart.update("none");
      });
      row.appendChild(cb);row.appendChild(sp);row.appendChild(tx);body.appendChild(row);
    });
    box.appendChild(det); chart.__mobileLegend=det;
  }

  // 🔔 patch94 — har chart ki ORIGINAL (desktop) tick settings pehle save karo.
  // Portrait me compact apply; landscape/desktop me EXACT wapas restore —
  // is se line charts ke labels rotate (50°) karke clear dikhte hain.
  function snapTicks(chart){
    if(chart.__tickOrig) return;
    const xs=(chart.config&&chart.config.options&&chart.config.options.scales&&chart.config.options.scales.x)||{};
    const ys=(chart.config&&chart.config.options&&chart.config.options.scales&&chart.config.options.scales.y)||{};
    const xt=xs.ticks||{}, yt=ys.ticks||{};
    chart.__tickOrig={
      x:{autoSkip:xt.autoSkip,maxTicksLimit:xt.maxTicksLimit,maxRotation:xt.maxRotation,
         minRotation:xt.minRotation,padding:xt.padding,font:xt.font,callback:xt.callback},
      y:{maxTicksLimit:yt.maxTicksLimit,font:yt.font}
    };
  }
  function putTick(t,o){
    Object.keys(o).forEach(k=>{
      if(o[k]===undefined){ try{ delete t[k]; }catch(e){ t[k]=undefined; } }
      else t[k]=o[k];
    });
  }
  function sync(chart){
    if(!chart.canvas) return;
    snapTicks(chart);
    const p=portrait();
    const orig=(chart.__legendOrig===undefined)?(chart.options&&chart.options.plugins&&chart.options.plugins.legend&&chart.options.plugins.legend.display!==false):chart.__legendOrig;
    chart.__legendOrig=orig;
    const xs=(chart.config&&chart.config.options&&chart.config.options.scales&&chart.config.options.scales.x)||{};
    const xt=xs.ticks||{};
    const ys=(chart.config&&chart.config.options&&chart.config.options.scales&&chart.config.options.scales.y)||{};
    const yt=ys.ticks||{};
    if(p){
      if(orig) addDropdown(chart);
      if(chart.options&&chart.options.plugins&&chart.options.plugins.legend) chart.options.plugins.legend.display=false;
      // 🔔 patch97b — portrait LINE charts ki plot area chhoti (~170-260px) hoti hai;
      // 6 time-labels overlap karte the. Type ke hisaab se 3 (line) / 6 (bar).
      // afterInit se hi apply hota hai (chartArea tab available nahi hota).
      xt.maxTicksLimit=(chart.config&&chart.config.type==='line')?3:6;
      xt.autoSkip=true; xt.maxRotation=45; xt.minRotation=0;
      xt.padding=4; xt.font={size:8,family:"'IBM Plex Sans', system-ui, sans-serif"};
      // 🔔 patch98 — weather jaise charts ke "Nov 28, 12:01 AM" labels portrait me
      // time-only karo. Landscape/desktop par snapshot se ORIGINAL wapas aa jayega.
      xt.callback=function(v){ const z=String(this.getLabelForValue(v));
        return z.replace(/^[A-Za-z]{3}\s+\d{1,2},\s*/,""); };
      yt.maxTicksLimit=5; yt.font={size:8,family:"'IBM Plex Sans', system-ui, sans-serif"};
    }else{
      removeDropdown(chart);
      if(chart.options&&chart.options.plugins&&chart.options.plugins.legend) chart.options.plugins.legend.display=orig;
      putTick(xt,chart.__tickOrig.x);
      putTick(yt,chart.__tickOrig.y);
    }
  }
  Chart.register({
    id:"mobileChartHelper",
    afterInit(chart){ try{ sync(chart); }catch(e){} },
    beforeUpdate(chart){ try{ sync(chart); }catch(e){} },
    beforeDestroy(chart){ removeDropdown(chart); }
  });

  let t=null;
  function rotate(){
    try{
      const list=Chart.instances?Object.values(Chart.instances):[];
      list.forEach(c=>{ try{ sync(c); c.update("none"); }catch(e){} });
    }catch(e){}
  }
  const schedule=()=>{ clearTimeout(t); t=setTimeout(rotate,180); };
  window.addEventListener("resize",schedule);
  window.addEventListener("orientationchange",schedule);
})();
