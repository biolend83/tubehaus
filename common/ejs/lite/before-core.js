// TubeHaus: 0.9.0 asks for its parsers with require() and clones with structuredClone; both given here, and jsc is its default export
var require=typeof require!=="undefined"?require:function(n){return n==="meriyah"?meriyah:astring};
if(typeof structuredClone==="undefined"){var structuredClone=function c(o){if(o===null||typeof o!=="object")return o;if(o instanceof RegExp)return new RegExp(o.source,o.flags);if(Array.isArray(o))return o.map(c);var r={};for(var k in o)if(Object.prototype.hasOwnProperty.call(o,k))r[k]=c(o[k]);return r}}
