// Map demo: drop markers at self or at the last map click, draw a circle, list this plugin's own items with Go To and
// Remove, and show or hide them with a map group. It only ever acts on items this plugin created: the bridge refuses
// to remove anyone else's, and "Remove all of mine" asks the bridge which items carry this plugin's owner tag.
import { useState } from 'react';
import {
  addCircle,
  addMarker,
  createMapGroup,
  getManagedShapeUids,
  getManagedUids,
  getPluginMarkers,
  getPluginShapes,
  panTo,
  removeMapGroup,
  removeMarker,
  removeShape,
  setGroupVisible,
  useMapEvent,
  useMapItems,
  useSelfLocation,
  type GeoPoint,
} from '@takx-reactive/sdk';
import { button, color, input, Notice, Section, useAction, useBridgeStatus } from './ui';

// TAKX 5.8 files a marker under the Explorer group of its CoT type (a-f-G: Markers/.../Friendly); addMarker's
// `group` has no effect there (docs/decisions/46-markers-and-map-items.md).
const TYPE = 'a-f-G';
const TYPE_GROUP = 'Friendly';
// A TAKX user group of this plugin's own: listed under the Explorer's Groups, removed with the panel.
const MY_GROUP = 'takx-reactive example';
// Whether this page created MY_GROUP (and hasn't removed it). Module state, so it survives switching pages. Not looked
// up by name: a group of the user's or another plugin's may have the same name, and the bridge acts only on ours.
let groupCreated = false;

export function MapPage() {
  const blocked = useBridgeStatus('addMarker', 'removeMarker', 'addCircle', 'removeShape', 'getPluginMarkers', 'getPluginShapes');
  const self = useSelfLocation();
  const click = useMapEvent('mapClick');
  const [name, setName] = useState('Demo marker');
  const [created, setCreated] = useState(groupCreated);
  const { error, run } = useAction();

  // The live item stream, narrowed to what this page created.
  const mine = new Set([...getManagedUids(), ...getManagedShapeUids()]);
  const items = useMapItems().filter((i) => mine.has(i.uid));
  // From TAKX's real visibility (the item stream), so it is right after switching pages and for markers dropped later.
  const markers = items.filter((i) => getManagedUids().has(i.uid));
  const allHidden = markers.length > 0 && markers.every((m) => !m.visible);

  const drop = (at: GeoPoint) => run(() => addMarker({ lat: at.lat, lng: at.lng, title: name || 'Demo marker', type: TYPE }));
  const remove = (uid: string) => run(() => (getManagedShapeUids().has(uid) ? removeShape(uid) : removeMarker(uid)));
  const removeAll = () =>
    run(() => {
      // From the bridge, not the page's own list: it includes items from before a page reload.
      for (const m of getPluginMarkers()) removeMarker(m.uid);
      for (const s of getPluginShapes()) removeShape(s.uid);
    });
  const toggleMine = () =>
    run(() => {
      // Hides or shows this plugin's markers in Friendly only; other plugins' and the user's never change.
      return setGroupVisible(TYPE_GROUP, allHidden);
    });
  const toggleGroup = () =>
    run(() => {
      const ok = created ? removeMapGroup(MY_GROUP) : createMapGroup(MY_GROUP);
      if (ok) setCreated((groupCreated = !created));
      return ok;
    });

  if (blocked) return <Notice id="map-blocked">{blocked}</Notice>;

  return (
    <div>
      <Section title="Drop a marker">
        <div style={{ display: 'flex', gap: 6, flexWrap: 'wrap' }}>
          <input id="map-name" aria-label="Marker name" value={name} onChange={(e) => setName(e.target.value)} style={{ ...input, flex: '1 1 120px' }} />
          <button id="map-drop-self" type="button" style={button} disabled={!self} onClick={() => self && drop(self)}>
            At self
          </button>
          <button id="map-drop-click" type="button" style={button} disabled={!click} onClick={() => click && drop(click)}>
            At last click
          </button>
          <button
            id="map-add-circle"
            type="button"
            style={button}
            disabled={!self}
            onClick={() => self && run(() => addCircle({ center: self, radius: 250, title: 'Demo circle', archive: false }))}
          >
            Circle around self
          </button>
        </div>
        {!self && <p style={{ color: color.muted, fontSize: 12, margin: '6px 0 0' }}>TAKX has no self location yet.</p>}
      </Section>

      {error && <Notice id="map-error">{error}</Notice>}

      <Section title={`My items (${items.length})`}>
        {items.length === 0 && <p style={{ color: color.muted, fontSize: 12, margin: 0 }}>Nothing yet: drop a marker.</p>}
        {items.map((i) => (
          <div key={i.uid} data-item={i.uid} style={{ display: 'flex', alignItems: 'center', gap: 6, padding: '4px 0', borderTop: `1px solid ${color.border}` }}>
            <span style={{ flex: 1, minWidth: 0, overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap', fontSize: 13 }}>
              {i.title || i.uid} <span style={{ color: color.muted, fontSize: 11 }}>{i.radius ? 'circle' : i.type}</span>
            </span>
            <button type="button" style={button} disabled={i.lat === null || i.lng === null} onClick={() => run(() => panTo(i.lat!, i.lng!))}>
              Go To
            </button>
            <button type="button" data-remove={i.uid} style={button} onClick={() => remove(i.uid)}>
              Remove
            </button>
          </div>
        ))}
        <button id="map-remove-all" type="button" style={{ ...button, marginTop: 8 }} onClick={removeAll}>
          Remove all of mine
        </button>
      </Section>

      <Section title="Group">
        <p id="map-group-note" style={{ color: color.muted, fontSize: 12, margin: '0 0 8px' }}>
          TAKX files your markers ({TYPE}) under its {TYPE_GROUP} group, so Hide/Show works through {TYPE_GROUP} and changes
          only this plugin's markers there, never anyone else's. The group you create here stays empty: the SDK has no call
          to put an item into a group on TAKX 5.8.
        </p>
        <div style={{ display: 'flex', gap: 6, flexWrap: 'wrap' }}>
          <button id="map-group-visible" type="button" style={button} onClick={toggleMine}>
            {allHidden ? `Show mine in ${TYPE_GROUP}` : `Hide mine in ${TYPE_GROUP}`}
          </button>
          <button id="map-group-create" type="button" style={button} onClick={toggleGroup}>
            {created ? `Remove group "${MY_GROUP}"` : `Create group "${MY_GROUP}"`}
          </button>
        </div>
      </Section>
    </div>
  );
}
