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
  useMapGroups,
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

export function MapPage() {
  const blocked = useBridgeStatus('addMarker', 'removeMarker', 'addCircle', 'removeShape', 'getPluginMarkers', 'getPluginShapes');
  const self = useSelfLocation();
  const click = useMapEvent('mapClick');
  const [name, setName] = useState('Demo marker');
  const [hidden, setHidden] = useState(false);
  const { error, run } = useAction();

  // The live item stream, narrowed to what this page created.
  const mine = new Set([...getManagedUids(), ...getManagedShapeUids()]);
  const items = useMapItems().filter((i) => mine.has(i.uid));
  const myGroup = useMapGroups().some((g) => g.childGroups.some((c) => c.name === MY_GROUP));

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
      const ok = setGroupVisible(TYPE_GROUP, hidden);
      if (ok) setHidden(!hidden);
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
        <p style={{ color: color.muted, fontSize: 12, margin: '0 0 8px' }}>
          Your markers sit in TAKX's {TYPE_GROUP} group. Hiding it hides only this plugin's items there, never anyone else's.
        </p>
        <div style={{ display: 'flex', gap: 6, flexWrap: 'wrap' }}>
          <button id="map-group-visible" type="button" style={button} onClick={toggleMine}>
            {hidden ? `Show mine in ${TYPE_GROUP}` : `Hide mine in ${TYPE_GROUP}`}
          </button>
          <button id="map-group-create" type="button" style={button} onClick={() => run(() => (myGroup ? removeMapGroup(MY_GROUP) : createMapGroup(MY_GROUP)))}>
            {myGroup ? `Remove group "${MY_GROUP}"` : `Create group "${MY_GROUP}"`}
          </button>
        </div>
      </Section>
    </div>
  );
}
